package com.dataocean.module.feedback.service.impl;

import static com.dataocean.common.Times.instant;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.ASSIGN;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.CLOSE;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.CLOSED_OTHER;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.IN_PROGRESS;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.MERGED;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.PENDING;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.PROCESS;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.RESOLVED;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.SOURCE_DATA;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.TO_VERIFY;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.VERIFY;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.VIEW;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.WAITING;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.assignable;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.canWork;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.displayStatus;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.owner;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.ownsOpenWork;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.requireIssue;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.tasksPaused;

import com.dataocean.common.Ids;
import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.common.TextSearch;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.UserContext;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.feedback.entity.FeedbackProtocol.IssueRow;
import com.dataocean.module.feedback.entity.po.FeedbackWorkflowPO;
import com.dataocean.module.feedback.entity.query.FeedbackIssueQuery;
import com.dataocean.module.feedback.entity.vo.FeedbackIssueDetailVO;
import com.dataocean.module.feedback.entity.vo.FeedbackIssueDetailVO.Report;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeRetryVO;
import com.dataocean.module.feedback.entity.vo.FeedbackMergePreviewVO;
import com.dataocean.module.feedback.entity.vo.FeedbackTaskVO;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper.ActivityRow;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Issue;
import com.dataocean.module.feedback.mapper.FeedbackQueryIssueMapper;
import com.dataocean.module.feedback.mapper.FeedbackResolutionMapper;
import com.dataocean.module.feedback.mapper.FeedbackTaskMapper;
import com.dataocean.module.feedback.mapper.FeedbackTaskMapper.Progress;
import com.dataocean.module.feedback.mapper.FeedbackTaskMapper.Task;
import com.dataocean.module.feedback.service.FeedbackIssueQueryService;
import com.dataocean.module.feedback.service.FeedbackKnowledgeWorkflowService;
import com.dataocean.module.feedback.service.FeedbackNoticeService;
import com.dataocean.module.iam.entity.vo.UserOptionVO;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.query.entity.vo.QuerySourceOptionVO;
import com.dataocean.module.query.service.QueryFailureEvents;
import com.dataocean.module.query.service.QueryService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * 在当前访问范围内查询队列和事项办理投影。
 */
@Service
@RequiredArgsConstructor
public class FeedbackIssueQueryServiceImpl implements FeedbackIssueQueryService {

    /**
     * 反馈来源编码包含主动点踩与两类系统自动线索。
     */
    private static final Set<String> ORIGINS =
            Set.of("USER_DISLIKE", QueryFailureEvents.KNOWLEDGE_GAP, QueryFailureEvents.TECHNICAL_FAILURE);

    /**
     * 事项队列与操作台账。
     */
    private final FeedbackMapper feedback;

    /**
     * 问数自动入队线索。
     */
    private final FeedbackQueryIssueMapper queryIssues;

    /**
     * 与权限、人员状态及授权变化协调。
     */
    private final AuthorizationGuard guard;

    /**
     * 查询当前办理及证据权限。
     */
    private final PermissionService permissions;

    /**
     * 读取当前来源和输出权限。
     */
    private final AccessScopeService access;

    /**
     * 读取按权裁剪的原问题及实际复验事实。
     */
    private final QueryService queries;

    /**
     * 读取和交付站内回告。
     */
    private final FeedbackNoticeService notices;

    /**
     * 维护事项下独立任务及当前结果引用。
     */
    private final FeedbackTaskMapper tasks;

    /**
     * 所选发布版本的历史复验事实。
     */
    private final FeedbackResolutionMapper resolutions;

    /**
     * 共用复验、处理人资格和结案条件。
     */
    private final FeedbackVerificationPolicy verification;

    /**
     * 按当前证据权限组装补充与主从关系。
     */
    private final FeedbackIssueLifecycleServiceImpl lifecycleService;

    /**
     * 知识主线队列在分页前按实际阶段和资格查找。
     */
    private final FeedbackKnowledgeWorkflowMapper workflows;

    /**
     * 详情同步回读知识主线，避免界面拼接两份事项版本。
     */
    private final FeedbackKnowledgeWorkflowService knowledgeWorkflow;

    /**
     * 待验证事项先按当前复验资格筛选，列表和计数共享同一读快照。
     */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public PageVO<IssueRow> issues(FeedbackIssueQuery query) {
        guard.lockShared();
        permissions.require(VIEW);
        String scope = query.getScope() == null || query.getScope().isEmpty() ? "ALL" : query.getScope();
        String origin = query.getOrigin();
        String status = query.getStatus();
        if (!Set.of("ALL", "MINE", "OWNED", "CLOSED", "MERGE").contains(scope)) {
            // 内部候选查询不作为外部队列分组。
            throw BizIllegalException.invalid("无效的事项分组");
        }
        if ("MERGE".equals(scope)) {
            // 合并候选只供协调者在同一来源内核对。
            permissions.require(ASSIGN);
            if (query.getSourceId() == null || query.getSourceId().isBlank()) {
                // 空白编号会被转换为无筛选条件，合并候选必须明确数据源。
                throw BizIllegalException.invalid("请选择要核对的同源事项");
            }
        }
        if (origin != null && !ORIGINS.contains(origin)) {
            // 拒绝未知来源，避免筛选错误被误解成空结果。
            throw BizIllegalException.invalid("无效的事项来源");
        }
        if (status != null
                && !Set.of(PENDING, IN_PROGRESS, WAITING, TO_VERIFY, RESOLVED, CLOSED_OTHER, MERGED)
                        .contains(status)) {
            // 只接受队列实际展示的状态编码。
            throw BizIllegalException.invalid("无效的事项状态");
        }
        long actor = UserContext.getUser();
        boolean mine = "MINE".equals(scope);
        boolean canClose = permissions.has(CLOSE);
        Long sourceId = Ids.nullable(query.getSourceId());
        Long issueId = Ids.nullable(query.getIssueId());
        String keywordPattern = keywordPattern(query.getKeyword());
        String assigneePattern = keywordPattern(query.getAssignee());
        var verifySources = mine && permissions.has(VERIFY) && permissions.has("query.view")
                ? access.current(actor).stream()
                        .map(item -> Ids.parse(item.getSource().getId()))
                        .toList()
                : List.<Long>of();
        Map<Long, Todo> verificationTodos = new LinkedHashMap<>();
        if (mine
                && (status == null || TO_VERIFY.equals(status) || IN_PROGRESS.equals(status))
                && (canClose || !verifySources.isEmpty())) {
            // 关联修复可先于主线复验，在主分页前核对实时资格和实际结果。
            var candidates = feedback.verificationCandidates(
                    sourceId, issueId, origin, keywordPattern, status, assigneePattern, verifySources, canClose);
            for (var candidate : candidates) {
                var todo = verificationTodo(candidate, actor, canClose);
                if (todo != null) {
                    // 复用入队时判定的实际动作，列表与详情使用同一个入口。
                    verificationTodos.put(candidate.id(), todo);
                }
            }
        }
        // 普通队列不读取原问，合并候选沿用详情的证据权限。
        var evidenceScope =
                "MERGE".equals(scope) && permissions.has("feedback.evidence") && permissions.has("query.view")
                        ? access.findSource(actor, sourceId).orElse(null)
                        : null;
        // 分页前核对整条原问，避免受限内容通过匹配数量或页码泄露。
        var questionMatchIds = evidenceScope == null || keywordPattern == null
                ? List.<Long>of()
                : feedback
                        .matchingMergeQuestions(sourceId, queries.feedbackRuleSignature(evidenceScope), keywordPattern)
                        .stream()
                        .filter(match -> queries.feedbackText(evidenceScope, match.question()) != null)
                        .map(FeedbackMapper.MergeQuestionMatch::id)
                        .toList();
        var page = feedback.list(
                query.<Issue>toFixedOrderMpPage(),
                sourceId,
                issueId,
                scope,
                origin,
                keywordPattern,
                status,
                assigneePattern,
                actor,
                permissions.has(ASSIGN),
                permissions.has(PROCESS),
                mine ? knowledgeTodoIds(actor) : List.of(),
                List.copyOf(verificationTodos.keySet()),
                canClose,
                questionMatchIds);
        var workflowByIssue = page.getRecords().isEmpty()
                ? Map.<Long, FeedbackWorkflowPO>of()
                : workflows
                        .selectByIds(page.getRecords().stream().map(Issue::id).toList())
                        .stream()
                        .collect(Collectors.toMap(FeedbackWorkflowPO::getIssueId, value -> value));
        var handoffIssues = workflowByIssue.values().stream()
                .filter(flow -> "HANDOFF".equals(flow.getStepCode()))
                .map(FeedbackWorkflowPO::getIssueId)
                .toList();
        var pendingHandoffs =
                handoffIssues.isEmpty() ? Set.<Long>of() : Set.copyOf(workflows.pendingHandoffs(handoffIssues));
        var related = mine && !page.getRecords().isEmpty()
                ? relatedTodos(page.getRecords().stream().map(Issue::id).toList(), actor)
                : Map.<Long, Todo>of();
        var previews = FeedbackMergePreviews.load(
                feedback,
                queries,
                evidenceScope,
                page.getRecords().stream().map(Issue::id).toList());
        return PageVO.from(page, row -> {
            var ownedTask = related.get(row.id());
            // 等待接续的必要影响优先，已经有效派给本人的复验其次。
            var todo = ownedTask != null && "安排剩余影响".equals(ownedTask.action())
                    ? ownedTask
                    : verificationTodos.getOrDefault(row.id(), ownedTask);
            return summary(
                    row,
                    workflowByIssue.get(row.id()),
                    todo,
                    pendingHandoffs.contains(row.id()),
                    previews.get(row.id()));
        });
    }

    /**
     * @param action 列表说明的实际办理动作
     * @param task 详情应打开的确切关联任务，无任务时进入主线
     */
    private record Todo(String action, String task) {}

    /**
     * 当前页的关联待办使用与详情相同的任务身份。
     */
    private Map<Long, Todo> relatedTodos(List<Long> issues, long actor) {
        var codes = permissions.effective(actor);
        var checkSources = codes.containsAll(Set.of(PROCESS, "feedback.evidence", "query.view"))
                ? access.current(actor).stream()
                        .map(item -> Ids.parse(item.getSource().getId()))
                        .toList()
                : List.<Long>of();
        var todos = new LinkedHashMap<Long, Todo>();
        for (var item :
                tasks.pageTodos(issues, actor, permissions.has(PROCESS), permissions.has(ASSIGN), checkSources)) {
            // 排序后的第一项是当前事项最需要本人处理的关联工作。
            var todo =
                    switch (item.kind()) {
                        case "REPAIR_IMPACT" -> new Todo("安排剩余影响", "repair:" + item.taskId());
                        case "CHECK_IMPACT" -> new Todo("安排剩余影响", "check:" + item.taskId());
                        case "CHECK" -> new Todo("提交核查结论", "check:" + item.taskId());
                        default -> new Todo("办理关联修复", "repair:" + item.taskId());
                    };
            todos.putIfAbsent(item.issueId(), todo);
        }
        return todos;
    }

    /**
     * 阶段待办先核对角色具备的原有治理、知识及发布功能。
     */
    private List<Long> knowledgeTodoIds(long actor) {
        var codes = permissions.effective(actor);
        if (!codes.containsAll(Set.of(PROCESS, "feedback.evidence", "query.view"))) {
            return List.of();
        }
        var steps = new java.util.ArrayList<String>();
        if (codes.containsAll(Set.of("governance.view", "governance.confirm"))) {
            steps.add("GOVERNANCE");
        }
        if (codes.containsAll(Set.of("knowledge.edit", "knowledge.view"))) {
            steps.add("DOCUMENT");
        }
        if (codes.containsAll(Set.of("releases.view", "releases.publish"))) {
            steps.add("RELEASE");
        }
        if (codes.contains("releases.view")) {
            steps.add("EXISTING");
        }
        steps.add("HANDOFF");
        if (codes.contains(CLOSE)) {
            steps.add("EXPLAIN");
        }
        var sources = access.current(actor).stream()
                .map(item -> Ids.parse(item.getSource().getId()))
                .toList();
        if (sources.isEmpty()) {
            return List.of();
        }
        var work = steps.isEmpty() ? List.<Long>of() : workflows.todos(actor, steps, sources);
        return java.util.stream.Stream.of(
                        work, workflows.checkTodos(actor, sources), tasks.remainingImpactTodos(actor, sources))
                .flatMap(List::stream)
                .distinct()
                .toList();
    }

    /**
     * 待验证的主事项或独立任务使用详情同一套复验与结案判断。
     */
    private Todo verificationTodo(Issue row, long actor, boolean canClose) {
        var work = tasks.list(row.id(), false);
        if (workflows.selectById(row.id()) != null) {
            boolean valid =
                    verification.validVerification(row, null, verification.currentVerification(row, null), false);
            if (canClose
                    && verification.canCloseIssue(row, actor)
                    && valid
                    && verification.associatedVerified(row, false)) {
                return new Todo("结案并回告", "main");
            }
            if (verification.canVerifyResult(row, null, verification.currentResult(row, null), valid, actor)) {
                return new Todo(null, "main");
            }
            // 知识主线尚未通过时不以关联任务的复验替代事项结案资格。
            canClose = false;
        }
        if (work.isEmpty()) {
            // 旧单任务使用事项当前结果和复验引用。
            boolean valid =
                    verification.validVerification(row, null, verification.currentVerification(row, null), false);
            if (canClose && valid) {
                return new Todo("结案并回告", "main");
            }
            return verification.canVerifyResult(row, null, verification.currentResult(row, null), valid, actor)
                    ? new Todo("复验实际修复", "main")
                    : null;
        }
        if (canClose && verification.verifiedTasks(row, work, false)) {
            return new Todo("结案并回告", "main");
        }
        return work.stream()
                // 只要一项必要结果可以重新复验，直接定位该关联任务。
                .filter(task -> verification.canVerifyResult(
                        row,
                        task,
                        verification.currentResult(row, task),
                        verification.validVerification(row, task, verification.currentVerification(row, task), false),
                        actor))
                .findFirst()
                .map(task -> new Todo("复验关联修复", "repair:" + task.taskId()))
                .orElse(null);
    }

    /**
     * 数据源筛选遵从与列表相同的查看权限。
     */
    @Override
    @Transactional
    public List<QuerySourceOptionVO> sources() {
        guard.lockShared();
        permissions.require(VIEW);
        return feedback.issueSources();
    }

    /**
     * 在同一读快照中分页统计具有反馈查看、处理权限的启用人员。
     */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public PageVO<UserOptionVO> candidates(PageQuery query, String keyword) {
        guard.lockShared();
        permissions.require(ASSIGN);
        String pattern = keywordPattern(keyword);
        return PageVO.from(
                feedback.candidates(query.toFixedOrderMpPage(), pattern),
                user -> new UserOptionVO(
                        Ids.text(user.id()), user.username(), user.displayName(), "ENABLED", user.version(), true));
    }

    /**
     * 每次回看实时检查证据及源授权，主事项与任务使用相同的裁剪结果。
     */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public FeedbackIssueDetailVO detail(String id) {
        guard.lockShared();
        permissions.require(VIEW);
        var row = requireIssue(feedback.issue(Ids.parse(id)));
        long actor = UserContext.getUser();
        var scope = permissions.has("feedback.evidence") && permissions.has("query.view")
                ? access.findSource(actor, row.sourceId()).orElse(null)
                : null;
        boolean fromRating = "USER_DISLIKE".equals(row.origin());
        var question = scope == null
                ? null
                : queries.feedbackQuestion(
                        row.requestId(), scope, fromRating ? feedback.firstReportAt(row.id()) : null);
        boolean evidenceAllowed = question != null;
        var reports = evidenceAllowed && fromRating
                ? feedback.reports(row.id()).stream()
                        .map(report -> new Report(
                                report.id(), visibleText(scope, report.reason()), instant(report.occurredAt())))
                        .toList()
                : List.<Report>of();
        var incidents = fromRating
                ? List.<FeedbackIssueDetailVO.QueryIncident>of()
                : queryIssues.incidents(row.id()).stream()
                        .map(entry -> new FeedbackIssueDetailVO.QueryIncident(
                                entry.requestId(),
                                entry.state(),
                                entry.phase(),
                                entry.diagnostic(),
                                entry.executionState(),
                                instant(entry.failedAt())))
                        .toList();
        var last = feedback.latestReview(row.id(), evidenceAllowed);
        var history = feedback.activities(row.id(), evidenceAllowed).stream()
                .map(entry -> activity(evidenceAllowed ? scope : null, entry))
                .toList();
        var work = tasks.list(row.id(), false);
        var visibleScope = evidenceAllowed ? scope : null;
        var progress = work.isEmpty()
                ? Map.<Integer, Progress>of()
                : tasks.currentProgress(row.id(), evidenceAllowed).stream()
                        .collect(Collectors.toMap(Progress::taskId, Function.identity()));
        var flow = workflows.selectById(row.id());
        var remaining = work.isEmpty()
                ? Map.<Integer, String>of()
                : tasks.remainingImpacts(row.id()).stream()
                        .collect(Collectors.toMap(
                                FeedbackTaskMapper.RemainingImpact::taskId, FeedbackTaskMapper.RemainingImpact::note));
        var currentWorkflow = knowledgeWorkflow.detail(id);
        return new FeedbackIssueDetailVO(
                summary(
                        row,
                        flow,
                        null,
                        currentWorkflow != null && currentWorkflow.handoffPending(),
                        evidenceAllowed && permissions.has(ASSIGN) && question.getQuestion() != null
                                ? FeedbackMergePreviews.load(feedback, queries, scope, List.of(row.id()))
                                        .get(row.id())
                                : null),
                row.version(),
                row.direction(),
                assignable(row) && permissions.has(ASSIGN),
                owner(row, actor) && permissions.has(PROCESS),
                !evidenceAllowed,
                question,
                reports,
                incidents,
                last == null ? null : activity(evidenceAllowed ? scope : null, last),
                history,
                resolution(row, null, actor, visibleScope, work),
                work.stream()
                        // 按任务逐项投影，沿用同一原问证据的裁剪结果。
                        .map(task -> taskDetail(
                                row,
                                task,
                                progress.get(task.taskId()),
                                actor,
                                visibleScope,
                                flow != null,
                                remaining.get(task.taskId())))
                        .toList(),
                lifecycleService.lifecycleDetail(row, actor, scope, work),
                currentWorkflow);
    }

    /**
     * 复用现有办理资格，在同一事项和版本下按原问可见性回看失败依据。
     */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public FeedbackKnowledgeRetryVO knowledgeRetry(String id, String binding) {
        guard.lockShared();
        permissions.require(VIEW);
        var row = requireIssue(feedback.issue(Ids.parse(id)));
        var flow = workflows.selectById(row.id());
        long actor = UserContext.getUser();
        if (flow == null
                || !"EXISTING".equals(flow.getStepCode())
                || row.pendingSupplement()
                || !verification.canSubmitKnowledge(row, null, actor)) {
            // 仅当前可关联生效版本的人能回看本事项的失败依据。
            throw BizIllegalException.denied();
        }
        var scope = access.requireSource(actor, row.sourceId());
        var attempts = resolutions.failedKnowledgeAttempts(row.id(), Ids.parse(binding));
        if (attempts.isEmpty()) {
            // 同事项、同版本尚无失败，按首次关联流程办理。
            return null;
        }
        var latest = attempts.get(0);
        return new FeedbackKnowledgeRetryVO(
                visibleText(scope, latest.actual()),
                visibleText(scope, latest.dataBasis()),
                attempts.stream()
                        .flatMap(attempt -> Stream.of(attempt.checkMethod(), attempt.dataBasis()))
                        .map(text -> visibleText(scope, text))
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList());
    }

    /**
     * 基础信息在列表和详情保持一致。
     */
    private IssueRow summary(
            Issue row, FeedbackWorkflowPO flow, Todo todo, boolean handoffPending, FeedbackMergePreviewVO preview) {
        String status = displayStatus(row);
        return new IssueRow(
                Ids.text(row.id()),
                Ids.text(row.sourceId()),
                row.sourceName(),
                row.origin(),
                status,
                Ids.text(row.assigneeId()),
                row.assigneeName(),
                instant(row.createdAt()),
                instant(row.updatedAt()),
                row.summary(),
                row.referenceCount(),
                todo != null && todo.action() != null
                        ? todo.action()
                        : switch (status) {
                            case PENDING -> "分派负责人";
                            case WAITING -> "等待用户补充";
                            case IN_PROGRESS, TO_VERIFY -> flow == null
                                    ? "核查并确认归因"
                                    : switch (flow.getStepCode()) {
                                        case "GOVERNANCE" -> "修改治理条目";
                                        case "DOCUMENT" -> "GOVERNANCE".equals(flow.getRoute()) ? "核对受影响文档" : "修订知识章节";
                                        case "RELEASE" -> "核对并发布";
                                        case "EXISTING" -> "核对已生效版本";
                                        case "HANDOFF" -> handoffPending ? "等待接手确认" : "记录移交";
                                        case "EXTERNAL_WAIT" -> "等待修复生效";
                                        case "EXTERNAL_VERIFY" -> "复验实际修复";
                                        case "VERIFY" -> "用原问题复验";
                                        case "CLOSE" -> "结案并回告";
                                        case "EXPLAIN" -> "说明并结案";
                                        default -> "核查并确认归因";
                                    };
                            case MERGED -> "查看主事项";
                            default -> "查看结果";
                        },
                todo == null ? null : todo.task(),
                preview);
    }

    /**
     * 事项和任务的历史基础字段可见，正文统一检查证据权限。
     */
    private FeedbackIssueDetailVO.Activity activity(AccessScopeVO scope, ActivityRow row) {
        return new FeedbackIssueDetailVO.Activity(
                row.version(),
                row.action(),
                row.actor(),
                row.assignee(),
                row.direction(),
                visibleText(scope, row.note()),
                visibleText(scope, row.rootCause()),
                visibleText(scope, row.conclusion()),
                instant(row.occurredAt()),
                row.taskId(),
                Ids.text(row.relatedIssueId()),
                row.completionRound(),
                row.closureCode());
    }

    /**
     * 非获准业务正文不参与详情拼装。
     */
    private String visibleText(AccessScopeVO scope, String text) {
        return scope == null ? null : queries.feedbackText(scope, text);
    }

    /**
     * 处理能力按当前任务投影，主事项统一提供结案能力和回告状态。
     */
    private FeedbackIssueDetailVO.Resolution resolution(
            Issue row, Task task, long actor, AccessScopeVO scope, List<Task> work) {
        var flow = task == null ? workflows.selectById(row.id()) : null;
        boolean separate = task == null && !work.isEmpty() && flow == null;
        var result = separate ? null : verification.currentResult(row, task);
        var record = separate ? null : verification.currentVerification(row, task);
        boolean valid = verification.validVerification(row, task, record, false);
        boolean canClose = task == null && permissions.has(CLOSE) && verification.canCloseIssue(row, actor);
        String direction = task == null ? row.direction() : task.direction();
        boolean external = task == null && verification.canRecordExternalResult(row, actor);
        boolean canSubmit = external && "TECHNICAL".equals(direction)
                || !separate
                        && (task == null ? ownsOpenWork(row, actor) : canWork(row, task, actor))
                        && "TECHNICAL".equals(direction)
                        && permissions.has(PROCESS)
                        && (task == null
                                ? flow == null && feedback.hasCurrentReview(row.id(), actor)
                                : task.reviewed());
        boolean canVerify = verification.canVerifyResult(row, task, result, valid, actor);
        boolean canCheck = canVerify
                && scope != null
                && result != null
                && verification.supportsReplay(result)
                && verification.replayScope(actor, row.sourceId()) != null;
        // 直接重跑和重建后追问分别授权，不向办理人下发原用户的前轮。
        boolean canReplay = canCheck && queries.canReplayFeedback(row.requestId(), scope);
        boolean canRebuild = canCheck && !canReplay && queries.canRebuildFeedback(row.requestId(), scope);
        var summary = result == null
                ? null
                : new FeedbackIssueDetailVO.ProcessingResult(
                        result.version(),
                        result.impact(),
                        visibleText(scope, result.summary()),
                        visibleText(scope, result.checkMethod()),
                        visibleText(scope, result.referenceText()),
                        visibleText(scope, result.regression()),
                        instant(result.submittedAt()),
                        scope == null || result.knowledgeBindingId() == null
                                ? null
                                : Ids.text(result.knowledgeBindingId()),
                        visibleText(scope, result.sourceRepairer()));
        var checked = record == null
                ? null
                : new FeedbackIssueDetailVO.Recheck(
                        record.version(),
                        record.decision(),
                        valid,
                        visibleText(scope, record.testScope()),
                        visibleText(scope, record.expected()),
                        visibleText(scope, record.actual()),
                        visibleText(scope, record.dataBasis()),
                        instant(record.verifiedAt()),
                        scope != null && record.verifierId() == actor ? record.recheckRequestId() : null,
                        record.recheckRequestId() != null);
        var notice = task == null && (RESOLVED.equals(row.status()) || CLOSED_OTHER.equals(row.status()))
                ? notices.status(row.id())
                : null;
        var delivery = notice == null
                ? null
                : new FeedbackIssueDetailVO.NoticeStatus(
                        notice.state(), instant(notice.sentAt()), instant(notice.readAt()));
        return new FeedbackIssueDetailVO.Resolution(
                canSubmit,
                canVerify,
                canClose
                        && !row.pendingSupplement()
                        && TO_VERIFY.equals(row.status())
                        && (separate ? verification.verifiedTasks(row, work, false) : valid)
                        && (flow == null
                                || (!workflows.waitingOnCheck(row.id())
                                        && verification.associatedVerified(row, false))),
                canClose && !workflows.waitingOnCheck(row.id()) && verification.canExplainClose(row, work),
                summary,
                checked,
                delivery,
                !separate && scope != null && verification.canSubmitKnowledge(row, task, actor),
                canReplay,
                canRebuild,
                canReplay || canRebuild
                        ? queries.latestFeedbackReplay(row.requestId(), verification.replayAfter(task, result))
                        : null,
                external && SOURCE_DATA.equals(direction)
                        || task != null
                                && SOURCE_DATA.equals(task.direction())
                                && canWork(row, task, actor)
                                && task.reviewed()
                                && permissions.has(PROCESS));
    }

    /**
     * 展示单个任务的责任、当前结果及协调操作，正文仍受原问证据授权约束。
     */
    private FeedbackTaskVO taskDetail(
            Issue row,
            Task task,
            Progress progress,
            long actor,
            AccessScopeVO scope,
            boolean guided,
            String remainingImpact) {
        boolean owns = Objects.equals(row.assigneeId(), actor);
        boolean open = assignable(row) && !tasksPaused(row);
        boolean canAssign = open && permissions.has(ASSIGN) && (!guided || owns && remainingImpact != null);
        return new FeedbackTaskVO(
                task.taskId(),
                task.direction(),
                Ids.text(task.assigneeId()),
                task.assigneeName(),
                visibleText(scope, task.scopeText()),
                task.status(),
                canWork(row, task, actor) && IN_PROGRESS.equals(task.status()) && permissions.has(PROCESS),
                canAssign,
                remainingImpact == null
                        && (!task.waitingExternal() || guided)
                        && (canAssign || (open && owns && permissions.has(PROCESS))),
                task.waitingExternal(),
                remainingImpact != null,
                visibleText(scope, remainingImpact),
                progress == null
                        ? null
                        : new FeedbackTaskVO.Progress(
                                visibleText(scope, progress.workDone()), visibleText(scope, progress.nextStep())),
                resolution(row, task, actor, scope, List.of()));
    }

    /**
     * 对筛选关键字保留字面匹配，空白输入交由 Mapper 省略条件。
     */
    private String keywordPattern(String keyword) {
        return keyword == null || keyword.isBlank() ? null : TextSearch.pattern(keyword);
    }
}
