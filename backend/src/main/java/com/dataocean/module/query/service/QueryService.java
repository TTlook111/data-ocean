package com.dataocean.module.query.service;

import static com.dataocean.common.Times.instant;
import static com.dataocean.module.query.service.QueryProtocol.TERMINAL;

import com.dataocean.common.Ids;
import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.common.security.UserContext;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.query.entity.dto.AskQueryDTO;
import com.dataocean.module.query.entity.po.QueryConversationPO;
import com.dataocean.module.query.entity.vo.FeedbackQuestionVO;
import com.dataocean.module.query.entity.vo.QueryAcceptedVO;
import com.dataocean.module.query.entity.vo.QueryAnswerRefVO;
import com.dataocean.module.query.entity.vo.QueryConversationVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.entity.vo.QueryEvidenceVO;
import com.dataocean.module.query.entity.vo.QuerySnapshotVO;
import com.dataocean.module.query.entity.vo.QuerySnapshotVO.ClarificationVO;
import com.dataocean.module.query.entity.vo.QueryTurnVO;
import com.dataocean.module.query.entity.vo.QueryWorkbenchCheckVO;
import com.dataocean.module.query.entity.vo.QueryWorkbenchSourceVO;
import com.dataocean.module.query.mapper.QueryConversationMapper;
import com.dataocean.module.query.mapper.QueryExplanationMapper.Explanation;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Input;
import com.dataocean.module.query.mapper.QueryRequestMapper.ReadHead;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryProtocol.Clarification;
import com.dataocean.module.query.service.QueryProtocol.RatingAnswer;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RunInput;

import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;

/**
 * 单源问数的命令、实际运行与当前权限下的结果回读。
 */
@Service
@RequiredArgsConstructor
public class QueryService {

    /**
     * 可据实登记未通过的原问复验状态，包含待澄清和澄清等待期已结束。
     */
    private static final Set<String> FAILED_FEEDBACK_REPLAY_STATES =
            Set.of("RESULT_DELIVERED", "KNOWLEDGE_INSUFFICIENT", "TECHNICAL_FAILURE", "WAITING", "WAIT_EXPIRED");

    /**
     * 与授权修改共享放行锁。
     */
    private final AuthorizationGuard guard;
    /**
     * 轮次的确切本人与固化状态。
     */
    private final QueryRequestMapper requests;
    /**
     * 会话与本人同源轮次的真实归属。
     */
    private final QueryConversationMapper conversations;

    /**
     * 反馈追问只接受复验人自行重建且与原范围相同的前文。
     */
    private final QueryContext context;

    /**
     * 串行同一用户的防重命令，避免并行新建孤立会话。
     */
    private final IdentityDirectory users;
    /**
     * 在同一可信身份下核对澄清时的当前来源权限。
     */
    private final QueryRunAccess runAccess;
    /**
     * 新问数接收前核对实际所需模型节点的配置。
     */
    private final QueryModels models;
    /**
     * 交付后独立跟踪解释修订。
     */
    private final QueryExplanations explanations;
    /**
     * 当前数据源访问与输出限制。
     */
    private final AccessScopeService access;
    /**
     * 重新核对后台任务发起人的当前资格。
     */
    private final ServiceActorPermission actors;
    /**
     * 当前分开的 SQL 回看权限。
     */
    private final PermissionService permissions;
    /**
     * 当前目录与可用连接。
     */
    private final GovernanceCatalog catalog;
    /**
     * 固定版本当前是否可用。
     */
    private final KnowledgeVersionService versions;

    /**
     * 回看纯知识答复时按固定版本取正式原文。
     */
    private final KnowledgeQueryIndex publishedIndex;
    /**
     * 平台事务与业务源读分开。
     */
    private final TransactionTemplate tx;
    /**
     * 读写限量结果和执行依据。
     */
    private final JsonCodec json;
    /**
     * 指纹可用于核对，且不会保存绑定参数原文。
     */
    private final Fingerprints fingerprints;

    /**
     * 回看和反馈证据采用统一输出规则。
     */
    private final QueryOutput output = new QueryOutput();
    /**
     * 列出可回看的有效来源，并按当前权限和模型配置返回提交资格。
     */
    public List<QueryWorkbenchSourceVO> sources() {
        permissions.require("query.view");
        return workbenchSources(access.current(UserContext.getUser()), permissions.has("query.ask"));
    }

    /**
     * 首次进入和后续核对使用同一份访问权限和必需节点判断。
     */
    private List<QueryWorkbenchSourceVO> workbenchSources(List<AccessScopeVO> scopes, boolean mayAsk) {
        var sources = scopes.stream()
                .filter(scope -> "ENABLED"
                        .equals(catalog.source(Ids.parse(scope.getSource().getId()), false)
                                .lifecycle()))
                .toList();
        var readiness = !mayAsk || sources.isEmpty()
                ? null
                : models.readiness(
                        sources.stream().anyMatch(scope -> !scope.getRules().isEmpty()));

        return sources.stream()
                .map(scope -> {
                    // 只向具有提问权限的账号展示模型配置阻断原因。
                    var row = scope.getSource();
                    if (!mayAsk) {
                        // 缺少提问功能时仍允许回看授权历史。
                        return new QueryWorkbenchSourceVO(
                                row.getId(), row.getName(), ErrorCode.PERMISSION_DENIED.getCode(), null);
                    }
                    var block = readiness.block(!scope.getRules().isEmpty());
                    return new QueryWorkbenchSourceVO(
                            row.getId(),
                            row.getName(),
                            block == null ? 0 : block.code().getCode(),
                            block == null ? null : block.reason());
                })
                .toList();
    }

    /**
     * 核对本人同源可见轮次。只有当前仍可查看的轮次才返回版本，任何缺项均不披露原因或正文。
     */
    public QueryWorkbenchCheckVO refresh(
            long source, String conversation, List<String> ids, List<String> knownVersions) {
        if (ids == null || ids.isEmpty() || ids.size() > 40 || conversation == null && ids.size() != 1) {
            // 窗口沿用会话导航的四十轮范围，尚未取得会话时只核对当前轮。
            throw BizIllegalException.invalid("请指定当前会话中待核对的轮次");
        }
        var requestsInView = ids.stream().map(this::uuid).distinct().toList();
        var conversationId = conversation == null ? null : uuid(conversation);
        if (knownVersions != null && knownVersions.size() > 40) {
            throw BizIllegalException.invalid("已读版本超过当前会话窗口");
        }
        Set<String> known = knownVersions == null ? Set.of() : new HashSet<>(knownVersions);
        return tx.execute(status -> {
            guard.lockShared();
            permissions.require("query.view");
            long user = UserContext.getUser();
            var codes = permissions.effective(user);
            boolean mayAsk = permissions.has("query.ask");
            var scopes = access.current(user);
            var sources = workbenchSources(scopes, mayAsk);
            var sourceId = Ids.text(source);
            if (sources.stream().noneMatch(option -> sourceId.equals(option.getId()))) {
                // 已撤销或停用的源只更新来源列表，不读取轮次。
                return new QueryWorkbenchCheckVO(sources, List.of());
            }
            var scope = scopes.stream()
                    .filter(item -> sourceId.equals(item.getSource().getId()))
                    .findFirst()
                    .orElseThrow();
            String signature = output.signature(scope.getRules());
            var cutoff = LocalDateTime.now(ZoneOffset.UTC).minusDays(1);
            var checkedBindings = new HashMap<Long, Boolean>();
            var turns = new ArrayList<QueryWorkbenchCheckVO.Turn>();
            var inspect = new ArrayList<String>();
            for (var head : requests.readHeads(user, source, conversationId, requestsInView)) {
                // 同一次事务中，同一固定绑定的治理、暂停和依赖只核对一次。
                boolean live = liveResult(head.state(), head.hasResult(), head.executedAt(), cutoff);
                if ((live || "KNOWLEDGE_DELIVERED".equals(head.state()))
                        && (!mayAsk
                                || !signature.equals(head.ruleSignature())
                                || head.bindingId() == null
                                || !checkedBindings.computeIfAbsent(
                                        head.bindingId(), binding -> readableBinding(source, binding)))) {
                    continue;
                }
                boolean sql = live && codes.contains("query.sql");
                String version = readVersion(head, live, sql);
                if (live && !scope.getRules().isEmpty() && !known.contains(version)) {
                    // 未见过的受限快照须检查实际单元格，旧数据也可能含有当前禁止的内容。
                    inspect.add(head.id());
                }
                turns.add(new QueryWorkbenchCheckVO.Turn(head.id(), version, live, sql));
            }
            if (!inspect.isEmpty()) {
                var readable = new HashSet<String>();
                for (var saved : requests.readResultContents(user, source, signature, inspect)) {
                    try {
                        output.checkResult(scope.getRules(), json.read(saved.result(), QueryDataVO.class), json);
                        readable.add(saved.id());
                    } catch (BizIllegalException denied) {
                        // 单轮含受限内容只撤下该轮，其余异常交由整次核对处理。
                        if (denied.getCode() != ErrorCode.PERMISSION_DENIED.getCode()) {
                            throw denied;
                        }
                    }
                }
                turns.removeIf(turn -> inspect.contains(turn.getId()) && !readable.contains(turn.getId()));
            }
            return new QueryWorkbenchCheckVO(sources, turns);
        });
    }

    /**
     * 生效范围变化只撤下对应轮次，依赖服务不可用则让整次读取失败。
     */
    private boolean readableBinding(long source, long binding) {
        try {
            versions.requirePinnedForQuery(source, binding);
            return true;
        } catch (BizIllegalException denied) {
            if (denied.getStatus() >= 500) {
                throw denied;
            }
            return false;
        }
    }

    /**
     * 历史仅返回当前用户的实际同源问题摘要。
     */
    public List<QueryTurnVO> history(long source) {
        permissions.require("query.view");
        long user = UserContext.getUser();
        access.requireSource(user, source);
        return requests.history(user, source).stream()
                .map(row -> new QueryTurnVO(row.id(), row.question(), row.state(), instant(row.createdAt())))
                .toList();
    }

    /**
     * 同源工作台导航保持真实会话编号和最新轮次。
     */
    public List<QueryConversationVO> conversations(long source) {
        permissions.require("query.view");
        long user = UserContext.getUser();
        access.requireSource(user, source);
        return conversations.history(user, source).stream()
                .map(this::conversation)
                .toList();
    }

    /**
     * 按当前身份和实时来源权限检索全部同源对话，计数与取数共享读快照。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageVO<QueryConversationVO> searchConversations(long source, String keyword, PageQuery page) {
        permissions.require("query.view");
        long user = UserContext.getUser();
        access.requireSource(user, source);
        String term = keyword.strip();
        if (term.isEmpty()) {
            // 空输入使用最近列表，不把空白当作全量搜索。
            throw BizIllegalException.invalid("请输入对话关键词");
        }
        return PageVO.from(conversations.search(page.toFixedOrderMpPage(), user, source, term), this::conversation);
    }

    /**
     * 对话列表和搜索只给出导航所需的标题及最新轮次，不携带回答数据。
     */
    private QueryConversationVO conversation(QueryConversationPO row) {
        return new QueryConversationVO(
                row.getId(), row.getTitle(), row.getLatestRequestId(), instant(row.getUpdatedAt()));
    }

    /**
     * 跨用户会话查询和撤权后的回读都拒绝。
     */
    public List<QueryTurnVO> turns(String id) {
        permissions.require("query.view");
        long user = UserContext.getUser();
        var conversation = conversations.selectById(uuid(id));
        if (conversation == null || conversation.getUserId() != user) {
            throw BizIllegalException.missing();
        }
        access.requireSource(user, conversation.getSourceId());
        return conversations.turns(conversation.getId()).stream()
                .map(row -> new QueryTurnVO(row.id(), row.question(), row.state(), instant(row.createdAt())))
                .toList();
    }

    /**
     * 接收原始问题和命令，网络重放不再生成新的轮次。
     */
    public QueryAcceptedVO ask(AskQueryDTO input, String header) {
        return submit(input, header, null);
    }

    /**
     * 只按当前账号和原命令核实回执。首问以自身编号建立会话，追问必须匹配原会话。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public QueryAcceptedVO receipt(long source, String conversation, String header) {
        permissions.require("query.view");
        permissions.require("query.ask");
        long user = UserContext.getUser();
        access.requireSource(user, source);
        String expected = conversation == null ? null : uuid(conversation);
        var request = requests.byCommand(user, uuid(header));
        if (request == null) {
            // 仅表示当前未读到提交，重试仍须携带同一命令，由原提交事务串行防重。
            return null;
        }
        if (request.userId() != user
                || request.sourceId() != source
                || request.recheckOriginId() != null
                || !Objects.equals(request.conversationId(), expected == null ? request.id() : expected)) {
            // 不披露其他来源、会话或反馈复验命令的轮次。
            throw BizIllegalException.missing();
        }
        return new QueryAcceptedVO(request.id());
    }

    /**
     * 在办理人的当前权限下重跑原问，保留原补充和原业务日锚点。追问要求本人重建前轮。
     */
    public QueryAcceptedVO replayFeedback(String id, AccessScopeVO scope, String command, String previousId) {
        var original = visibleRequest(uuid(id));
        if (!visibleFeedbackInput(original, scope)) {
            // 不能披露的正文不能作为重跑输入。
            throw BizIllegalException.state("原问题的条件无法完整、安全地用于复验");
        }
        if (!directReplay(original, scope)) {
            // 先核对原主体当前来源和规则，再以办理人本人的前轮作为新请求的会话位置。
            if (previousId == null || !canRebuildFeedback(id, scope)) {
                // 没有完整、可比的前轮时不派发独立问题。
                throw BizIllegalException.state("原问依赖会话前文，请先在本人同源会话中重建原范围");
            }
            var parent = owned(previousId, UserContext.getUser());
            return submit(
                    new AskQueryDTO(
                            Ids.text(original.sourceId()),
                            original.question(),
                            parent.id(),
                            parent.conversationId(),
                            true),
                    command,
                    original);
        }
        if (previousId != null) {
            // 单轮原问不接纳额外条件。
            throw BizIllegalException.invalid("该原问无需重建前文");
        }
        return submit(
                new AskQueryDTO(Ids.text(original.sourceId()), original.question(), null, null, false),
                command,
                original);
    }

    /**
     * 只复用当前可核对的原问与补充，不把其他人的对话历史传给模型。
     */
    public boolean canReplayFeedback(String id, AccessScopeVO scope) {
        var row = visibleRequest(uuid(id));
        return visibleFeedbackInput(row, scope) && directReplay(row, scope);
    }

    /**
     * 前轮未交付时即使有会话指针也可能根本没有使用历史。只允许按确切的空快照重放已补全月份的原问。
     */
    private boolean directReplay(Request row, AccessScopeVO scope) {
        if (row.previousId() == null || !row.inheritContext()) {
            return true;
        }
        if (row.runInput() == null
                || row.supplement() == null
                || row.supplement().isBlank()) {
            // 缺失快照与确认没有历史不同，不把依赖上文的条件降级为独立查询。
            return false;
        }
        var frozen = json.read(row.runInput(), RunInput.class);
        var memory = frozen.memory();
        return memory != null
                && Objects.equals(
                        frozen.standaloneRound(), frozen.clarifications().size())
                && memory.timeAnchor() != null
                && memory.recent().isEmpty()
                && memory.earlier().isEmpty()
                && Objects.equals(frozen.signature(), feedbackRuleSignature(scope))
                && runAccess.mayRebuild(row, scope);
    }

    /**
     * 允许按本人会话重建追问，原提问人及复验人均须仍可用同一来源与规则。
     */
    public boolean canRebuildFeedback(String id, AccessScopeVO scope) {
        var row = visibleRequest(uuid(id));
        if (!visibleFeedbackInput(row, scope)
                || row.previousId() == null
                || !row.inheritContext()
                || row.runInput() == null
                || !runAccess.mayRebuild(row, scope)) {
            // 没有权威前文或原账号已失权时，不提供重建入口。
            return false;
        }
        var frozen = json.read(row.runInput(), RunInput.class);
        return frozen.memory() != null
                && !frozen.memory().recent().isEmpty()
                && Objects.equals(frozen.signature(), feedbackRuleSignature(scope));
    }

    /**
     * 原问与补充都需要通过同一来源下的当前披露检查。
     */
    private boolean visibleFeedbackInput(Request row, AccessScopeVO scope) {
        return row != null
                && Ids.text(row.sourceId()).equals(scope.getSource().getId())
                && Objects.equals(evidenceRuleSignature(row), feedbackRuleSignature(scope))
                && feedbackText(scope, row.question()) != null
                && (row.supplement() == null || feedbackText(scope, row.supplement()) != null);
    }

    /**
     * 办理详情只恢复本人的原问题复验轮次。
     */
    public String latestFeedbackReplay(String origin, LocalDateTime submittedAt) {
        return requests.latestFeedbackReplay(uuid(origin), UserContext.getUser(), submittedAt);
    }

    /**
     * 核对复验真实轮次、执行身份、现行输出规则和命中的正式绑定。
     */
    public boolean feedbackReplayMatches(
            String id,
            String origin,
            long actor,
            long source,
            long binding,
            LocalDateTime publishedAt,
            String ruleSignature,
            boolean passed) {
        var row = visibleRequest(uuid(id));
        if (!matchesFeedbackReplay(row, origin, actor, source, publishedAt, ruleSignature)) {
            return false;
        }
        if (!passed) {
            return FAILED_FEEDBACK_REPLAY_STATES.contains(row.state());
        }
        var original = visibleRequest(origin);
        return deliveredReplay(row, original)
                && Objects.equals(row.bindingId(), binding)
                && !Objects.equals(original.bindingId(), row.bindingId());
    }

    /**
     * 源数据复验允许沿用当前可用的原知识版本，成功须有实际只读交付结果。
     */
    public boolean sourceFeedbackReplayMatches(
            String id,
            String origin,
            long actor,
            long source,
            LocalDateTime effectiveAfter,
            String ruleSignature,
            boolean passed) {
        var row = visibleRequest(uuid(id));
        if (!matchesFeedbackReplay(row, origin, actor, source, effectiveAfter, ruleSignature)) {
            return false;
        }
        // 问数未交付可登记未通过，但不能作为修正已经生效的依据。
        if (!passed) {
            return FAILED_FEEDBACK_REPLAY_STATES.contains(row.state());
        }
        if (!deliveredReplay(row, visibleRequest(origin))) {
            return false;
        }
        versions.requireForFeedbackReplay(actor, source, row.bindingId());
        return true;
    }

    /**
     * 两类复验都必须有可对照的原问、相同补充和已交付的真实执行结果。
     */
    private boolean deliveredReplay(Request row, Request original) {
        return original != null
                && "RESULT_DELIVERED".equals(row.state())
                && "SUCCEEDED".equals(row.executionState())
                && row.executedAt() != null
                && row.bindingId() != null
                && Objects.equals(original.supplement(), row.supplement());
    }

    /**
     * 核对原问复验的归属、来源、起点时间和当前输出规则。
     */
    private boolean matchesFeedbackReplay(
            Request row, String origin, long actor, long source, LocalDateTime after, String ruleSignature) {
        return row != null
                && row.userId() == actor
                && row.sourceId() == source
                && origin.equals(row.recheckOriginId())
                && !row.createdAt().isBefore(after)
                && ruleSignature != null
                && ruleSignature.equals(feedbackReplayRuleSignature(row));
    }

    /**
     * 需要澄清的轮次尚未取得 SQL 执行许可，核对其实际运行时固化的输出规则。
     */
    private String feedbackReplayRuleSignature(Request row) {
        var signature = evidenceRuleSignature(row);
        if (signature == null
                && row.runInput() != null
                && ("WAITING".equals(row.state()) || "WAIT_EXPIRED".equals(row.state()))) {
            // 等待到期也保留原有运行快照，可供复验人事后核对。
            return json.read(row.runInput(), RunInput.class).signature();
        }
        return signature;
    }

    /**
     * 普通问数和治理复验共用命令防重、认证、排队及真实执行路径。
     */
    private QueryAcceptedVO submit(AskQueryDTO input, String header, Request original) {
        String command = uuid(header);
        long source = Ids.parse(input.getSourceId());
        String question = text(input.getQuestion(), 600);
        String requestedParent = input.getPreviousId() == null ? null : uuid(input.getPreviousId());
        String requestedConversation = input.getConversationId() == null ? null : uuid(input.getConversationId());
        boolean inherit = !Boolean.FALSE.equals(input.getInheritContext());
        var normalized = new AskQueryDTO(Ids.text(source), question, requestedParent, requestedConversation, inherit);
        var fingerprint = original == null
                ? fingerprints.command("query.submit", Ids.text(source), normalized)
                : fingerprints.command("query.feedback.replay", original.id(), normalized);
        var actor = UserContext.current();
        return tx.execute(status -> {
            guard.lockShared();
            users.lockAccount(actor.userId());
            actors.require(actor.userId(), actor.authenticationVersion(), "query.view", "query.ask");
            var scope = access.requireSource(actor.userId(), source);
            var replay = requests.byCommand(actor.userId(), command);
            if (replay != null) {
                // 重放只返回原收据，不把最新会话指针作为隐式新参数。
                boolean mismatched = replay.commandFingerprint() != null
                        ? !MessageDigest.isEqual(replay.commandFingerprint(), fingerprint)
                        : original != null
                                || replay.sourceId() != source
                                || !replay.question().equals(question)
                                || replay.inheritContext() != inherit
                                || (requestedParent != null && !requestedParent.equals(replay.previousId()))
                                || (requestedConversation != null
                                        && !requestedConversation.equals(replay.conversationId()))
                                || (requestedParent == null
                                        && requestedConversation == null
                                        && replay.previousId() != null);
                if (mismatched) {
                    throw BizIllegalException.conflict();
                }
                return new QueryAcceptedVO(replay.id());
            }
            String id = UUID.randomUUID().toString();
            var parent = requestedParent == null ? null : owned(requestedParent, actor.userId());
            if (requests.hasUnresolved(actor.userId(), source, question)
                    || parent != null && "UNKNOWN".equals(parent.executionState())) {
                throw BizIllegalException.state("原查询执行状态尚未核实");
            }
            var conversationId = requestedConversation != null
                    ? requestedConversation
                    : parent != null ? parent.conversationId() : id;
            String parentId = requestedParent;
            if (parent != null && (parent.sourceId() != source || !conversationId.equals(parent.conversationId()))) {
                throw BizIllegalException.missing();
            }
            if (original != null
                    && inherit
                    && context.rebuild(original, parent, feedbackRuleSignature(scope)) == null) {
                // 防重回执优先，首次受理必须具备完整且仍然可用的同范围前文。
                throw BizIllegalException.state("前轮已失效或与原范围不一致，请核对同一会话中的指标、筛选和日期");
            }
            if (!id.equals(conversationId)) {
                // 先完成会话归属核验，再向合法请求反馈配置状态。
                var conversation = conversations.lock(conversationId);
                if (conversation == null
                        || conversation.getUserId() != actor.userId()
                        || conversation.getSourceId() != source) {
                    throw BizIllegalException.missing();
                }
                parentId = parent == null ? conversation.getLatestRequestId() : parent.id();
            }
            // 在新轮次写入任何状态前确认配置，重放已有命令仍取原收据。
            models.requireReady(!scope.getRules().isEmpty());
            if (id.equals(conversationId)) {
                conversations.create(id, actor.userId(), source, question, id);
            } else {
                conversations.use(conversationId, id);
            }
            requests.insert(new Input(
                    id,
                    actor.userId(),
                    actor.authenticationVersion(),
                    source,
                    command,
                    parentId,
                    question,
                    conversationId,
                    inherit,
                    fingerprint,
                    original == null ? null : original.id(),
                    original == null ? null : original.supplement()));
            return new QueryAcceptedVO(id);
        });
    }

    /**
     * 每个补充命令只接受一次。重试任意历史命令不覆盖此后用户确认的内容。
     */
    public QueryAcceptedVO answer(String id, String header, String answer) {
        String command = uuid(header);
        String value = text(answer, 600);
        return tx.execute(status -> {
            guard.lockShared();
            var row = ownedRow(requests.lock(uuid(id)), UserContext.getUser());
            runAccess.actorScope(row);
            var answers = new ArrayList<Clarification>();
            if (row.runInput() != null) {
                // 锁住原请求后取最新的历史，避免并发答复覆盖新阶段。
                answers.addAll(json.read(row.runInput(), RunInput.class).clarifications());
            }
            for (var previous : answers) {
                if (command.equals(previous.command())) {
                    // 同一防重键只能重放相同内容。
                    if (!value.equals(previous.answer())) {
                        throw BizIllegalException.conflict();
                    }
                    return new QueryAcceptedVO(row.id());
                }
            }
            if (answers.isEmpty() && command.equals(row.clarificationCommand())) {
                // 兼容只有一个补充字段的旧请求。
                if (!value.equals(row.supplement())) {
                    throw BizIllegalException.conflict();
                }
                return new QueryAcceptedVO(row.id());
            }
            var combined = row.supplement() == null ? value : row.supplement() + "；" + value;
            if (combined.length() > 600) {
                // 不截断旧答案或超出既有原文、定位与模型输入容量。
                throw BizIllegalException.invalid("本轮补充内容合计不能超过 600 个字符，请精简后重试。");
            }
            answers.add(new Clarification(command, row.clarification(), value, null, null));
            if (requests.answer(row.id(), command, combined, json.write(answers)) == 1) {
                return new QueryAcceptedVO(row.id());
            }
            throw BizIllegalException.state("当前轮次已结束等待，请重新提问");
        });
    }

    /**
     * 取消动作以相同轮次为防重范围，停止在途调用仍要核实实际结果。
     */
    public QueryAcceptedVO cancel(String id) {
        var actor = UserContext.current();
        return tx.execute(status -> {
            guard.lockShared();
            var row = ownedRow(requests.lock(uuid(id)), actor.userId());
            access.requireSource(actor.userId(), row.sourceId());
            if (!TERMINAL.contains(row.state())) {
                requests.cancel(id);
            } else if ("RESULT_DELIVERED".equals(row.state())) {
                explanations.stop(id);
            }
            return new QueryAcceptedVO(id);
        });
    }

    /**
     * 回读与流式订阅共用同一归属和实时鉴权。
     */
    public QuerySnapshotVO read(String id) {
        return tx.execute(status -> {
            guard.lockShared();
            var row = owned(id, UserContext.getUser());
            permissions.require("query.view");
            var scope = access.requireSource(row.userId(), row.sourceId());
            QueryDataVO data = null;
            Reasoning reasoning = null;
            String state = row.state();
            String knowledge = null;
            if ("KNOWLEDGE_DELIVERED".equals(state)) {
                // 发布被暂停、权限或规则变化后不交付历史正文。
                permissions.require("query.ask");
                if (row.bindingId() == null
                        || !output.signature(scope.getRules()).equals(row.ruleSignature())) {
                    throw BizIllegalException.denied();
                }
                reasoning = json.read(row.reasoning(), Reasoning.class);
                knowledge = readDefinition(row, scope, reasoning);
            }
            if (hasLiveResult(row)) {
                // 读结果和依据时使用实际当前规则及固定正式版本。
                data = requireReadableResult(row, scope);
                reasoning = json.read(row.reasoning(), Reasoning.class);
                if (Boolean.TRUE.equals(reasoning.includeDefinition())) {
                    // 混合问题仅在原结果仍可读时一并交付同版定义。
                    knowledge = readDefinition(row, scope, reasoning);
                }
            }
            boolean sql = data != null && permissions.effective(row.userId()).contains("query.sql");
            var latest = data == null ? null : explanations.latest(row.id());
            var explanation = data == null ? null : explanations.snapshot(row, data, latest);
            if (explanation != null && output.restrictedContactText(scope.getRules(), explanation.getText())) {
                // 历史说明正文仍按当前客户电话规则复核。
                explanation.setText(null);
            }
            var answers = row.supplement() == null || row.runInput() == null
                    ? List.<ClarificationVO>of()
                    : json.read(row.runInput(), RunInput.class).clarifications().stream()
                            .map(item -> new ClarificationVO(
                                    output.readableClarification(scope.getRules(), item.prompt()), item.answer()))
                            .toList();
            return new QuerySnapshotVO(
                    row.id(),
                    Ids.text(row.sourceId()),
                    row.question(),
                    row.supplement(),
                    state,
                    row.executionState(),
                    failureDetail(row),
                    row.cancelRequested(),
                    output.readableClarification(scope.getRules(), row.clarification()),
                    answers,
                    data,
                    reasoning == null ? null : reasoning.evidence(),
                    sql && reasoning != null ? reasoning.sql() : null,
                    instant(row.createdAt()),
                    instant(row.executedAt()),
                    instant(row.updatedAt()),
                    row.conversationId(),
                    row.runVersion(),
                    explanation,
                    data == null ? null : new QueryAnswerRefVO(row.id(), 1),
                    readVersion(readHead(row, latest), data != null, sql),
                    knowledge);
        });
    }

    /**
     * 从当前仍可用的原发布取同一章节，纯知识答复和混合答复共享门禁。
     */
    private String readDefinition(Request row, AccessScopeVO scope, Reasoning reasoning) {
        var pinned = versions.requirePinnedForQuery(row.sourceId(), row.bindingId());
        var proof = reasoning.evidence();
        if (!Ids.text(pinned.documentRevisionId()).equals(proof.getRevisionId())) {
            throw BizIllegalException.denied();
        }
        var knowledge = publishedIndex.verifiedChunks(pinned).stream()
                .filter(chunk -> chunk.ordinal() == proof.getFragment())
                .map(KnowledgeQueryIndex.Chunk::body)
                .findFirst()
                .orElseThrow(BizIllegalException::denied);
        output.checkDisclosure(scope.getRules(), proof.getTitle(), knowledge);
        return knowledge;
    }

    /**
     * 只按预定义阶段和原因生成用户可见提示，避免回显源端或模型响应。
     */
    private String failureDetail(Request row) {
        if ("KNOWLEDGE_INSUFFICIENT".equals(row.state())) {
            // 只披露已知的运算限制，不直接透传内部原因。
            return switch (Objects.toString(row.failureCode(), "")) {
                case "MISSING_SHARE_EXCLUSION" -> "当前发布的占比公式只支持单个等值条件，无法核算排除某一状态后的占比。";
                case "MISSING_SHARE_UNION" -> "当前发布缺少合并多个取值的分子口径，不能用其中一项代替。";
                case "MISSING_SHARE_BASE" -> "已发布公式的分母范围与指定的总体不同，不能直接套用该占比。";
                case "MISSING_ROW_GRAIN" -> "当前没有按明细行计数的已发布口径。按对象去重会改变统计粒度。";
                case "MISSING_WEIGHT_BASIS" -> "指定的权重与现有均值公式不一致，需要确认对应的加权公式。";
                case "MISSING_UNIT_SCALE" -> "当前口径未确认所需的单位换算，不能直接更换单位。";
                case "MISSING_SUM_GRAIN" -> "当前没有按组内唯一键去重后再求和的口径。直接关联汇总可能重复计入。";
                case "UNSUPPORTED_TIME_WINDOWS" -> "当前一次查询无法处理多个独立时间范围，请分别发起查询。";
                case "QUERY_DOCUMENT_GAP" -> "当前发布内容不足以回答这个问题。";
                case "QUERY_RETRIEVAL_MISS" -> "当前发布中没有检索到可用依据。";
                case "NO_PUBLISHED_KNOWLEDGE" -> "当前数据源还没有可用的已发布知识。";
                default -> QueryCalculation.detail(row.failureCode());
            };
        }
        if (!"TECHNICAL_FAILURE".equals(row.state()) || row.failurePhase() == null) {
            // 历史记录可能没有诊断，其他终态由现有文案表达。
            return null;
        }
        String phase =
                switch (row.failurePhase()) {
                    case "RETRIEVING" -> "理解问题或检索知识";
                    case "GENERATING" -> "确定查询条件";
                    case "CHECKING" -> "复核查询口径和权限";
                    case "EXECUTING" -> "查询数据";
                    case "FINALIZING" -> "核对查询结果";
                    default -> "处理问数";
                };
        String cause =
                switch (Objects.toString(row.failureCode(), "")) {
                    case "SOURCE_CONNECTION_UNAVAILABLE" -> "连接数据源时出错，查询未发出。";
                    case "SOURCE_EXECUTION_UNCERTAIN" -> "无法确认原查询的执行结果。";
                    case "SOURCE_RESULT_NOT_RECOVERED" -> "原查询已结束，结果未取回。";
                    case "QUERY_RESULT_EXPIRED" -> "原查询结果已超过保留期限。";
                    case "QUERY_STEP_TIMEOUT" -> "此步骤的服务调用超时，未取得可用结果。";
                    case "QUERY_STEP_UNCONFIRMED" -> "无法核实此步骤的执行结果，也没有可用的恢复记录。";
                    case "QUERY_STEP_UNRECOVERABLE" -> "原步骤已结束，未取得可恢复的结果。";
                    case "QUERY_STEP_INPUT_CHANGED" -> "此步骤的原输入与回读请求不一致。";
                    case "MODEL_CONFIGURATION_UNAVAILABLE" -> "此步骤的模型节点当前不可用，请联系管理员。";
                    case "MODEL_AUTH" -> "模型服务拒绝了调用，请联系管理员检查模型配置。";
                    case "MODEL_RATE_LIMIT" -> "模型服务达到调用限额，请稍后重试。";
                    case "QUERY_BINDING_CONFLICT" -> "已收到你的补充，但没有匹配到一致的已发布口径。";
                    case "QUERY_PROTOCOL_INVALID" -> "内部服务返回的数据未通过格式核验。";
                    case "QUERY_SEMANTIC_MISMATCH" -> "复核发现查询计划与本次提问不一致，已停止执行。";
                    case "MODEL_QUOTA" -> "模型服务额度不足，请联系管理员核对。";
                    case "QUERY_PLAN_INVALID" -> "查询计划引用了本轮依据之外的内容，已停止执行。";
                    case "MODEL_FORMAT" -> "模型返回格式不符合要求。";
                    case "MODEL_RESULT_UNKNOWN" -> "未能确认模型服务的返回结果，请联系管理员核对模型连接和调用记录。";
                    case "MODEL_RECORD_UNAVAILABLE" -> "模型调用记录暂不可用。";
                    case "QUERY_STEP_FAILED" -> "此步骤的服务未返回可用结果。";
                    case "QUERY_LEASE_EXPIRED" -> "执行中断，无法恢复。";
                    default -> "此步骤出错，无法继续。";
                };
        return "在「" + phase + "」阶段中断。" + cause;
    }

    /**
     * 评价消费在调用方事务内锁定原问，返回归属与来源，不读取回答正文。
     */
    public QueryProtocol.FeedbackOrigin lockFeedbackOrigin(String answerId) {
        var row = requests.lock(answerId);
        return row == null || row.validation() ? null : new QueryProtocol.FeedbackOrigin(row.userId(), row.sourceId());
    }

    /**
     * 为已核对的站内回告确认原问归属，披露范围仍由反馈送达流程复核。
     */
    public QueryProtocol.FeedbackOrigin feedbackOrigin(String answerId) {
        var row = visibleRequest(answerId);
        return row == null ? null : new QueryProtocol.FeedbackOrigin(row.userId(), row.sourceId());
    }

    /**
     * 评价及重放使用原提问人、当前资格和确切的已交付回答。
     */
    public RatingAnswer ratingAnswer(String id, int revision, boolean lock) {
        if (revision != 1) {
            // 当前查询只交付一个基础回答修订。
            throw BizIllegalException.missing();
        }
        guard.lockShared();
        var principal = UserContext.current();
        var answer = uuid(id);
        if (lock) {
            // 与现有问数写入沿用相同的安全锁、人员锁和请求锁顺序。
            users.lockAccount(principal.userId());
        }
        var row = lock
                ? ownedRow(requests.lockOwned(answer, principal.userId()), principal.userId())
                : owned(answer, principal.userId());
        actors.require(principal.userId(), principal.authenticationVersion(), "query.view", "query.ask");
        var scope = access.requireSource(row.userId(), row.sourceId());
        if (!hasLiveResult(row)) {
            // 只对仍存在于当前交付窗口的结果接受评价。
            throw BizIllegalException.state("本次回答尚未交付或结果已超过保留期");
        }
        requireReadableResult(row, scope);
        var reasoning = row.reasoning() == null ? null : json.read(row.reasoning(), Reasoning.class);
        return new RatingAnswer(
                new QueryAnswerRefVO(row.id(), revision),
                row.userId(),
                row.sourceId(),
                row.executionId(),
                row.bindingId(),
                reasoning == null ? null : reasoning.evidence(),
                row.usageRefs());
    }

    /**
     * 反馈工作区使用已核验的当前源范围回查原问，授权差异时不给出历史正文。
     */
    public FeedbackQuestionVO feedbackQuestion(String id, AccessScopeVO scope) {
        return feedbackQuestion(id, scope, null);
    }

    /**
     * 有反馈发生时刻时才读取原回答，其他调用方继续使用原问及执行依据。
     */
    public FeedbackQuestionVO feedbackQuestion(String id, AccessScopeVO scope, LocalDateTime reportedAt) {
        var row = visibleRequest(uuid(id));
        if (row == null
                || !Ids.text(row.sourceId()).equals(scope.getSource().getId())
                || !output.signature(scope.getRules()).equals(evidenceRuleSignature(row))) {
            // 以原执行授权为可回看证据的上限，无法比较时保留事项基础信息。
            return null;
        }
        var reasoning = row.reasoning() == null ? null : json.read(row.reasoning(), Reasoning.class);
        QueryEvidenceVO evidence = reasoning == null ? null : reasoning.evidence();
        if (evidence != null && feedbackText(scope, evidence.getTitle()) == null) {
            // 知识文档名称也可能含有当前受限的业务含义。
            evidence = null;
        }
        String dataScope = null;
        String sql = null;
        String answerText = null;
        QueryDataVO answerData = null;
        if (hasLiveResult(row)) {
            try {
                // 查询结果和说明同时受当前权限、留存期限及原发布使用资格约束。
                var data = requireReadableResult(row, scope);
                dataScope = feedbackText(scope, data.getScope());
                if (reportedAt != null
                        && row.executedAt() != null
                        && !row.executedAt().isAfter(reportedAt)) {
                    // 复用当时的结果顺序，仅投影工作区核查需要的前五行。
                    answerText = feedbackText(scope, explanations.completedTextAt(row.id(), reportedAt));
                    if (data.getColumns() != null
                            && data.getRows() != null
                            && data.getColumns().stream()
                                    .allMatch(column -> feedbackText(scope, column.getName()) != null
                                            && feedbackText(scope, column.getLabel()) != null)) {
                        // 表头及附带文本也沿用业务证据的披露规则。
                        data.setScope(dataScope);
                        data.setUnit(feedbackText(scope, data.getUnit()));
                        if (data.getRows().size() > 5) {
                            data.setRows(List.copyOf(data.getRows().subList(0, 5)));
                            data.setTruncated(true);
                        }
                        answerData = data;
                    }
                }
                if (reasoning != null && permissions.has("query.sql")) {
                    sql = feedbackText(scope, reasoning.sql());
                }
            } catch (BizIllegalException unavailable) {
                // 知识停用时仍保留可核对的原问和证据身份。
            }
        }
        String question = feedbackText(scope, row.question());
        return new FeedbackQuestionVO(
                row.id(),
                question,
                feedbackText(scope, row.supplement()),
                instant(row.executedAt()),
                evidence,
                dataScope,
                sql,
                answerText,
                answerData,
                question == null || evidence == null || row.usageRefs() == null || dataScope == null);
    }

    /**
     * 读取已核权可看执行依据的历史治理身份，SQL 和具体业务值继续留在原证据接口。
     */
    public Map<GovernanceTarget, String> feedbackExecutedFacts(FeedbackQuestionVO question, long source) {
        if (question.getSql() == null) {
            return Map.of();
        }
        var row = visibleRequest(uuid(question.getAnswerId()));
        if (row == null
                || row.sourceId() != source
                || !"SUCCEEDED".equals(row.executionState())
                || row.usageRefs() == null) {
            return Map.of();
        }
        var usage = json.read(row.usageRefs(), QueryUsage.class);
        var facts = new LinkedHashMap<GovernanceTarget, String>();
        if (usage.facts() != null) {
            for (var fact : usage.facts()) {
                facts.put(
                        new GovernanceTarget(
                                source, Ids.parse(fact.objectId()), fact.kind(), Ids.parse(fact.targetId())),
                        fact.factRevisionId());
            }
        }
        return facts;
    }

    /**
     * 原问、反馈原因及后台自由文本沿用相同的输出限制。
     */
    public String feedbackText(AccessScopeVO scope, String text) {
        if (text == null) {
            // 到期的内容保持缺失，不以当前事实或占位文字冒充原文。
            return null;
        }
        try {
            output.checkSupported(scope.getRules());
            output.checkDisclosure(scope.getRules(), text);
            return text;
        } catch (QueryFailure restricted) {
            // 单项受限仅隐藏该字段，基础办理记录继续可用。
            return null;
        }
    }

    /**
     * 回告按原提问人当前授权核对，返回定位资格但不读取结果正文。
     */
    public boolean canOpenFeedbackAnswer(String id, long recipient, AccessScopeVO scope) {
        var row = visibleRequest(uuid(id));
        return row != null
                && row.userId() == recipient
                && Ids.text(row.sourceId()).equals(scope.getSource().getId())
                && Objects.equals(evidenceRuleSignature(row), feedbackRuleSignature(scope))
                && feedbackText(scope, row.question()) != null;
    }

    /**
     * 人工复验签名和回告权限沿用问数真实输出规则的定义。
     */
    public String feedbackRuleSignature(AccessScopeVO scope) {
        return output.signature(scope.getRules());
    }

    /**
     * 成功执行用许可摘要，未拿到执行许可的失败使用生成前已核验的范围。
     */
    private String evidenceRuleSignature(Request row) {
        return row.ruleSignature() != null ? row.ruleSignature() : row.failureRuleSignature();
    }

    /**
     * 与结果回看共用交付状态和到期边界。
     */
    private boolean hasLiveResult(Request row) {
        return liveResult(
                row.state(),
                row.result() != null,
                row.executedAt(),
                LocalDateTime.now(ZoneOffset.UTC).minusDays(1));
    }

    /**
     * 详情和轻量核权使用相同的实际交付状态及 24 小时边界。
     */
    private boolean liveResult(String state, boolean present, LocalDateTime executed, LocalDateTime cutoff) {
        return "RESULT_DELIVERED".equals(state) && present && executed != null && executed.isAfter(cutoff);
    }

    /**
     * 从刚刚实际披露的同一份请求、说明修订生成版本，不再查询平台库。
     */
    static ReadHead readHead(Request row, Explanation latest) {
        return new ReadHead(
                row.id(),
                row.sourceId(),
                row.state(),
                row.executionState(),
                row.cancelRequested(),
                row.runVersion(),
                row.updatedAt(),
                row.executedAt(),
                row.executionId(),
                row.result() != null,
                row.bindingId(),
                row.ruleSignature(),
                row.remainingMillis(),
                latest == null ? null : latest.revision(),
                latest == null ? null : latest.status(),
                latest == null ? null : latest.updatedAt(),
                latest == null ? null : latest.modelRevisionId(),
                latest == null ? null : latest.failureCode(),
                latest == null ? null : latest.text());
    }

    /**
     * 版本标识覆盖不可变交付所在代次、进度及当前可见性。它只用于比较，不能授权读取。
     */
    private String readVersion(ReadHead row, boolean live, boolean sql) {
        String result = live
                ? row.executionId() + "/" + row.executedAt() + "/" + row.bindingId() + "/" + row.ruleSignature()
                        + "/" + row.remainingMillis() + "/" + sql + "/"
                        + row.explanationRevision() + "/" + row.explanationStatus() + "/"
                        + row.explanationUpdatedAt() + "/" + row.explanationModelRevisionId() + "/"
                        + row.explanationFailureCode()
                : "";
        String version = row.runVersion() + "/" + row.updatedAt() + "/" + row.state() + "/" + row.executionState() + "/"
                + row.cancelRequested() + "/" + result;
        return HexFormat.of().formatHex(fingerprints.command("query.read-version", row.id(), version));
    }

    /**
     * 回读历史快照时使用当前授权、原绑定和与实时查询一致的内容校验。
     */
    private QueryDataVO requireReadableResult(Request row, AccessScopeVO scope) {
        var rules = scope.getRules();
        if (!output.signature(rules).equals(row.ruleSignature())) {
            // 旧输出签名无法代表当前限制。
            throw BizIllegalException.denied();
        }
        versions.requirePinnedForQuery(row.sourceId(), row.bindingId());
        var data = json.read(row.result(), QueryDataVO.class);
        output.checkResult(rules, data, json);
        return data;
    }

    /**
     * 订阅沿用当前源权限，完整答复通过结果回看门禁后才随状态交付。
     */
    public Progress progress(String id, long user) {
        return tx.execute(status -> {
            guard.lockShared();
            var head = requests.readHeads(user, null, null, List.of(uuid(id))).stream()
                    .findFirst()
                    .orElseThrow(BizIllegalException::missing);
            var scope = access.requireSource(user, head.sourceId());
            boolean live = liveResult(
                    head.state(),
                    head.hasResult(),
                    head.executedAt(),
                    LocalDateTime.now(ZoneOffset.UTC).minusDays(1));
            var explanation = live && head.explanationRevision() != null ? explanations.view(head) : null;
            String text = null;
            if (explanation != null && "COMPLETED".equals(explanation.getStatus())) {
                // 只有真正发送完成说明才读取结果正文，并按详情的当前资格复核。
                var row = owned(id, user);
                if (hasLiveResult(row)) {
                    requireReadableResult(row, scope);
                    if (!output.restrictedContactText(scope.getRules(), explanation.getText())) {
                        // SSE 与详情使用同样的文字限制。
                        text = explanation.getText();
                    }
                } else {
                    explanation = null;
                }
            }
            return new Progress(
                    head.id(),
                    head.state(),
                    head.executionState(),
                    head.cancelRequested(),
                    instant(head.updatedAt()),
                    head.runVersion(),
                    explanation == null ? null : explanation.getRevision(),
                    explanation == null ? null : explanation.getStatus(),
                    text);
        });
    }

    /**
     * 同一请求的状态和可交付答复使用同一个 SSE 游标。
     *
     * @param explanationText 已通过结果回看及文本校验的完整答复
     */
    public record Progress(
            String id,
            String state,
            String executionState,
            boolean cancelRequested,
            Instant updatedAt,
            int runVersion,
            Integer explanationRevision,
            String explanationStatus,
            String explanationText) {
        /**
         * 查询和独立解释都结束后关闭订阅。
         */
        public boolean terminal() {
            return TERMINAL.contains(state)
                    && !"QUEUED".equals(explanationStatus)
                    && !"GENERATING".equals(explanationStatus);
        }
    }

    /**
     * 原问题及历史答案只向本人定位。
     */
    private Request owned(String id, long user) {
        return ownedRow(visibleRequest(uuid(id)), user);
    }

    /**
     * 已锁与普通读取都以可信本人核对同一轮次。
     */
    private Request ownedRow(Request row, long user) {
        if (row == null || row.validation() || row.userId() != user) {
            throw BizIllegalException.missing();
        }
        return row;
    }

    /**
     * 即使知道后台验收请求编号也不能从工作台、复验或反馈入口读取。
     */
    private Request visibleRequest(String id) {
        var row = requests.get(id);
        return row == null || row.validation() ? null : row;
    }

    /**
     * 普通命令和请求路径采用稳定随机 UUID。
     */
    private String uuid(String value) {
        try {
            if (value != null && value.length() == 36) {
                return UUID.fromString(value).toString();
            }
        } catch (IllegalArgumentException invalid) {
            // 不回显外部传入内容。
        }
        throw BizIllegalException.invalid("请求编号格式不正确");
    }

    /**
     * 合理限制用户输入，输入错误不启动任务。
     */
    private String text(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw BizIllegalException.invalid("请输入有效的问数内容");
        }
        return value.strip();
    }
}
