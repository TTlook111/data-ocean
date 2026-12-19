package com.dataocean.module.query.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RunInput;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 只从本人同源会话中读取仍获准且可追溯的历史口径。
 */
@Service
@RequiredArgsConstructor
class QueryContext {

    /**
     * 明确换题的起始语用于截断此前主题，包含这轮之后的回看。
     */
    private static final Pattern NEW_TOPIC =
            Pattern.compile("^\\s*(?:换(?:个|一个|一道)问题|(?:另|再)问(?:个|一个)问题|新问题|换(?:个|一个)话题)[，,。.？?!！：:\\s]");

    /**
     * 仅识别只修改前后一天的短追问，保留带有其他条件的自然语言处理。
     */
    private static final Pattern ADJACENT_DAY =
            Pattern.compile("^\\s*(?:那(?:么)?|再)?\\s*([前后上下])(?:一|1)天\\s*(?:呢|的呢)?[？?。.!！\\s]*$");

    /**
     * 原始轮次只从权威库回读。
     */
    private final QueryRequestMapper requests;
    /**
     * 历史绑定仍须满足当前使用资格。
     */
    private final KnowledgeVersionService versions;
    /**
     * 固化的实际执行计划用于还原条件。
     */
    private final JsonCodec json;

    /**
     * 请求锚点使用真实接受时间，重启和补充不重新计算日期。
     */
    Memory capture(Request row, String ruleSignature) {
        return captureFrom(row, inherits(row) ? row.previousId() : null, ruleSignature);
    }

    /**
     * 从指定位置回看同一账号、同源且同一会话的有效历史。
     */
    private Memory captureFrom(Request row, String previous, String ruleSignature) {
        var recent = new ArrayList<MemoryTurn>();
        var earlier = new ArrayList<MemoryTurn>();
        // 一次回溯内同源的多个历史轮次可共享当前发布检查，不带到下一次外发。
        var checked = new HashSet<Long>();
        for (int i = 0; previous != null && i < 24; i++) {
            // 会话边界和换题语句都截断回溯。
            var turn = requests.get(previous);
            if (!belongs(row, turn)) {
                // 无法确认归属时不能越过该轮继续读取。
                break;
            }
            previous = inherits(turn) ? turn.previousId() : null;
            if (!usable(turn, ruleSignature, checked)) {
                // 过期或失权结果不进入记忆。
                continue;
            }
            var actual = json.read(turn.reasoning(), Reasoning.class);
            var plan = actual.plan();
            if (!verifiedScope(turn, plan)) {
                // 旧结果缺少必要的范围核验，不能复用，也不能跳过它回退到更早的错误范围。
                break;
            }
            if (recent.size() < 5) {
                // 原话与补充只来自仍可用的已交付轮次，业务结果本体不进入下一次外发。
                recent.add(new MemoryTurn(turn.id(), turn.question(), turn.supplement(), plan));
            } else if (plan != null && earlier.size() < 10) {
                // 更早只保存经核验的指标与条件摘要，保留原请求来源。
                earlier.add(new MemoryTurn(turn.id(), null, null, plan));
            }
        }
        Collections.reverse(recent);
        Collections.reverse(earlier);
        return new Memory(
                row.createdAt().toInstant(ZoneOffset.UTC).toString(), List.copyOf(recent), List.copyOf(earlier));
    }

    /**
     * 只用原问冻结的计划核对范围。交给工作者的历史全部来自复验人自己的同一会话。
     */
    Memory rebuild(Request original, Request previous, String rules) {
        if (original == null
                || original.runInput() == null
                || previous == null
                || !inherits(original)
                || previous.sourceId() != original.sourceId()
                || !usable(previous, rules, new HashSet<>())) {
            // 不允许将前轮缺失、已过期或失效的追问当成单轮问题运行。
            return null;
        }
        var frozen = json.read(original.runInput(), RunInput.class);
        var basis = frozen.memory();
        if (!rules.equals(frozen.signature())
                || basis == null
                || basis.timeAnchor() == null
                || basis.recent().isEmpty()) {
            // 原历史缺少可比依据时不猜测筛选条件。
            return null;
        }
        var actual = captureFrom(previous, previous.id(), rules);
        if (actual.recent().isEmpty()
                || !previous.id()
                        .equals(actual.recent().get(actual.recent().size() - 1).requestId())
                || !sameScope(basis.recent(), actual.recent())
                || !sameScope(basis.earlier(), actual.earlier())) {
            // 少一轮、多一轮或范围不同都不能替代原来的上下文。
            return null;
        }
        return new Memory(basis.timeAnchor(), actual.recent(), actual.earlier());
    }

    /**
     * 允许发布绑定升级，业务操作、字段、筛选、日期、分组与单位必须逐轮一致。
     */
    private boolean sameScope(List<MemoryTurn> original, List<MemoryTurn> rebuilt) {
        if (original.size() != rebuilt.size()) {
            // 不截取部分历史凑成可用范围。
            return false;
        }
        for (int i = 0; i < original.size(); i++) {
            // 对照权威执行计划，不向复验人披露原用户的历史原文。
            var before = original.get(i).plan();
            var now = rebuilt.get(i).plan();
            if (before == null
                    || now == null
                    || !Objects.equals(before.operation(), now.operation())
                    || !Objects.equals(before.metric(), now.metric())
                    || !Objects.equals(before.unit(), now.unit())
                    || !Objects.equals(before.fields(), now.fields())
                    || !Objects.equals(before.filters(), now.filters())
                    || !Objects.equals(before.time(), now.time())
                    || !Objects.equals(before.grouping(), now.grouping())) {
                // 核对失败只反馈范围不一致，不返回差异内的受限值。
                return false;
            }
        }
        return true;
    }

    /**
     * 只对当前已确认的主题沿用上下文，保留同一对话的历史导航。
     */
    private boolean inherits(Request row) {
        return row.inheritContext() && !NEW_TOPIC.matcher(row.question()).find();
    }

    /**
     * 判定纯相邻日追问的偏移方向，前天和昨天等绝对相对日继续用提问时钟。
     */
    Integer adjacentDay(String question) {
        var match = ADJACENT_DAY.matcher(question);
        if (!match.matches()) {
            // 更具体的问句仍交给普通计划节点处理。
            return null;
        }
        return "前".equals(match.group(1)) || "上".equals(match.group(1)) ? -1 : 1;
    }

    /**
     * 已冻结历史在后续调用前重新核对，失效时宁可停止也不继续外发。
     */
    void verify(Request row, String rules, Memory memory) {
        // 每次外发重新读取权威发布；同一批内仍逐轮核对归属、授权签名和时效。
        var checked = new HashSet<Long>();
        for (var item : java.util.stream.Stream.concat(memory.recent().stream(), memory.earlier().stream())
                .toList()) {
            var turn = requests.get(item.requestId());
            if (!belongs(row, turn) || !usable(turn, rules, checked) || !verifiedScope(turn, item.plan())) {
                throw QueryFailure.knowledge();
            }
        }
    }

    /**
     * 从仍获准的原轮次读取实际执行血缘，仅供服务端核验历史追问。
     */
    QueryUsage executionUsage(Request row, String rules, MemoryTurn previous) {
        var turn = requests.get(previous.requestId());
        if (!belongs(row, turn)
                || !usable(turn, rules, new HashSet<>())
                || !verifiedScope(turn, previous.plan())
                || !Objects.equals(
                        previous.plan(),
                        json.read(turn.reasoning(), Reasoning.class).plan())) {
            // 权威记录与冻结计划不一致时，不能继续沿用。
            throw QueryFailure.knowledge();
        }
        if (turn.usageRefs() == null) {
            // 旧轮次缺少执行血缘时，由工作者结算知识不足。
            return null;
        }
        var usage = json.read(turn.usageRefs(), QueryUsage.class);
        return usage == null || usage.objects() == null || usage.objects().isEmpty() ? null : usage;
    }

    /**
     * 用户、来源和对话三个边界必须同时满足。
     */
    private boolean belongs(Request current, Request older) {
        return older != null
                && current.userId() == older.userId()
                && current.sourceId() == older.sourceId()
                && Objects.equals(current.conversationId(), older.conversationId());
    }

    /**
     * 占比须记录独立分子依据，跨表组合计数须有范围核验血缘。旧结果仍可按原权限回看。
     */
    private boolean verifiedScope(Request turn, QueryProtocol.Plan plan) {
        if (plan != null && QuerySql.crossTableCount(plan)) {
            // 第一版组合曾可能在清理模型筛选时丢失用户条件。没有组合的单片段血缘继续有效。
            var usage = turn.usageRefs() == null ? null : json.read(turn.usageRefs(), QueryUsage.class);
            return usage != null
                    && usage.knowledge() != null
                    && (usage.schemaVersion() == 2
                            || usage.knowledge().stream()
                                    .noneMatch(ref -> ref.usages().contains("DIMENSION_BASIS")));
        }
        if (plan == null || !"COUNT_SHARE".equals(plan.operation())) {
            // 其他计划保持原有历史兼容性。
            return true;
        }
        var usage = turn.usageRefs() == null ? null : json.read(turn.usageRefs(), QueryUsage.class);
        return usage != null
                && usage.objects() != null
                && usage.objects().stream()
                        .flatMap(object -> object.columns().stream())
                        .anyMatch(column -> column.usages().contains("SHARE_SUBSET"));
    }

    /**
     * 历史权限、输出限制或正式知识变化会使对应上下文不可用。
     */
    private boolean usable(Request turn, String rules, Set<Long> checked) {
        if (!"RESULT_DELIVERED".equals(turn.state())
                || turn.result() == null
                || turn.bindingId() == null
                || turn.reasoning() == null
                || !rules.equals(turn.ruleSignature())
                || turn.executedAt() == null
                || !turn.executedAt().isAfter(LocalDateTime.now(ZoneOffset.UTC).minusDays(1))) {
            return false;
        }
        try {
            if (!checked.contains(turn.bindingId())) {
                // 只有核验成功才可复用，拒绝结果不会被误记为已通过。
                versions.requireCurrentEvidenceForQuery(turn.sourceId(), turn.bindingId());
                checked.add(turn.bindingId());
            }
            return true;
        } catch (BizIllegalException changed) {
            // 历史旧绑定或禁止范围不向后继请求传递。
            return false;
        }
    }
}
