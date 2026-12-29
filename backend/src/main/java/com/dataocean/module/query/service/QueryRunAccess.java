package com.dataocean.module.query.service;

import static com.dataocean.module.query.service.QueryProtocol.TERMINAL;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.PinnedEvidence;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 执行与澄清共用原发起人及在途权限核对。
 */
@Service
@RequiredArgsConstructor
class QueryRunAccess {

    /**
     * 查询当前轮次的租约、取消与终态。
     */
    private final QueryRequestMapper requests;

    /**
     * 核验并安装可信发起者。
     */
    private final ServiceActorPermission actors;

    /**
     * 解析发起者当前来源权限。
     */
    private final AccessScopeService access;

    /**
     * 核对已冻结的实际连接配置。
     */
    private final GovernanceCatalog catalog;

    /**
     * 确认当前发布仍可用于正式问数。
     */
    private final KnowledgeVersionService versions;

    /**
     * 计算与查询输出证据一致的规则签名。
     */
    private final QueryOutput output = new QueryOutput();

    /**
     * 当前请求取消、过期以及权限变化都先于下一外发节点。
     */
    AccessScopeVO checked(Request row) {
        var latest = requests.get(row.id());
        if (latest == null
                || latest.runVersion() != row.runVersion()
                || latest.leaseUntil() == null
                || !latest.leaseUntil().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            // 旧代次或已到期的租约不能继续执行。
            throw QueryFailure.technical();
        }
        if (latest.cancelRequested() || TERMINAL.contains(latest.state())) {
            // 取消或已经结束的事实优先于下一次外发。
            throw new QueryFailure("USER_CANCELLED");
        }
        return actorScope(row);
    }

    /**
     * 实时核对发起人有效权限和实际数据源授权。
     */
    AccessScopeVO actorScope(Request row) {
        actors.require(row.userId(), row.authenticationVersion(), "query.view", "query.ask");
        var scope = access.requireSource(row.userId(), row.sourceId());
        if (row.validation()) {
            // 领取、模型外发及执行中均受原审核人的当前权限约束。
            actors.require(row.userId(), row.authenticationVersion(), "test-cases.view", "test-cases.review");
        }
        if (row.recheckOriginId() != null) {
            // 空历史追问也要响应原提问人的撤权、停用和输出规则变更。
            var original = requests.get(row.recheckOriginId());
            if (original == null
                    || (row.inheritContext() || original.inheritContext() && original.previousId() != null)
                            && !mayRebuild(original, scope)) {
                throw BizIllegalException.denied();
            }
        }
        return scope;
    }

    /**
     * 复验人的同源权限不替代原提问人当前仍有效的身份、来源与输出范围。
     */
    boolean mayRebuild(Request original, AccessScopeVO verifier) {
        if (original == null
                || !Long.toString(original.sourceId())
                        .equals(verifier.getSource().getId())) {
            // 缺少可核验的原请求或原来源时不能重建。
            return false;
        }
        try {
            // 只核对账号，不安装原用户的身份执行复验。
            actors.require(original.userId(), original.authenticationVersion(), "query.view");
            var signature = output.signature(verifier.getRules());
            var stored = original.ruleSignature() != null ? original.ruleSignature() : original.failureRuleSignature();
            return signature.equals(stored)
                    && access.findSource(original.userId(), original.sourceId())
                            .filter(current -> signature.equals(output.signature(current.getRules())))
                            .isPresent();
        } catch (BizIllegalException denied) {
            // 账号已不可用时关闭入口，避免泄露主体状态。
            return false;
        }
    }

    /**
     * 当前规则的变更必须重新请求执行，本轮旧模型检查不复用。
     */
    List<OutputRuleVO> requireRules(Request row, String signature) {
        return matchingRules(checked(row).getRules(), signature);
    }

    /**
     * 在途 SQL 可能正由其他代次核实，源端取消仅依据原轮次的取消和授权事实。
     */
    void verifyRunning(Request row, long binding, String signature) {
        var latest = requests.get(row.id());
        if (latest == null) {
            // 无法确认执行记录时停止本次核验，不捏造用户取消。
            throw QueryFailure.technical();
        }
        if (latest.cancelRequested() || TERMINAL.contains(latest.state())) {
            // 仅终态或明确取消要求停止实际执行。
            throw new QueryFailure("USER_CANCELLED");
        }
        matchingRules(actorScope(row).getRules(), signature);
        verifyPinned(row, binding, null);
    }

    /**
     * 当前规则与原执行的规则签名必须一致。
     */
    private List<OutputRuleVO> matchingRules(List<OutputRuleVO> rules, String signature) {
        if (!signature.equals(output.signature(rules))) {
            // 继续执行必须保持输出权限的原受控范围。
            throw QueryFailure.denied();
        }
        return rules;
    }

    /**
     * 冻结的绑定、权限和连接配置在执行及交付前原子复核，并提供已核对的当前规则。
     */
    List<OutputRuleVO> verifyBinding(Request row, long binding, String signature, Long configuration) {
        var rules = requireRules(row, signature);
        verifyPinned(row, binding, configuration);
        return rules;
    }

    /**
     * 连接修订和发布资格均以原发起人的当前权限检查。
     */
    private void verifyPinned(Request row, long binding, Long configuration) {
        asActor(row, () -> {
            // 连接修订和发布资格均以同一可信发起人检查。
            if (configuration != null && !configuration.equals(catalog.lockConnectionRevisionForRead(row.sourceId()))) {
                // 已经冻结的执行只能使用原来的实际连接修订。
                throw QueryFailure.technical();
            }
            if (row.validation()) {
                // 即使命中了同源其他正式章节，验收交付也必须来自待发布候选。
                var trial = trial(row).binding();
                if (trial.id() != binding) {
                    // 选错版本是验收失败，不能命中“知识不足”的负例预期。
                    throw QueryFailure.technical("VALIDATION_WRONG_BINDING");
                }
                return trial;
            }
            return versions.requirePinnedForQuery(row.sourceId(), binding);
        });
    }

    /**
     * 调用者已安装真实执行人的授权上下文，只能取得这道题登记的候选。
     */
    PinnedEvidence trial(Request row) {
        if (!row.validation()) {
            throw QueryFailure.denied();
        }
        return versions.validationEvidence(row.sourceId(), row.id());
    }

    /**
     * 将可信发起者临时安装给必须复用会话检查的下游。
     */
    <T> T asActor(Request row, Supplier<T> read) {
        return actors.asActor(row.userId(), row.authenticationVersion(), read, "query.view", "query.ask");
    }
}
