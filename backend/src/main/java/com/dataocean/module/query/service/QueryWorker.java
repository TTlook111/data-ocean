package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.CredentialProtection;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Permit;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryDispatch.Action;
import com.dataocean.module.query.service.QueryDispatch.Stage;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RunInput;
import com.dataocean.module.query.service.QueryProtocol.SummaryDecision;
import com.dataocean.module.query.service.QuerySql.ValueComparison;
import com.dataocean.module.query.service.QueryTableSelection.Scope;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 调度、核验、执行与交付已提交的问数轮次。
 */
@Slf4j
@Service
@RequiredArgsConstructor
class QueryWorker {

    /**
     * 仅为确定的语义复核格式错误保留一次限时复核。
     */
    private static final int SEMANTIC_RETRY_SECONDS = 12;

    /**
     * 只补充物理表时，恢复同一轮的日期计算。
     */
    private static final String TABLE_CLARIFICATION = "有多个符合条件的同名表。请用模式名.表名指定要查询的表。";

    /**
     * 相邻日需要确认原表上要移动的日期条件。
     */
    private static final String ADJACENT_DATE_CLARIFICATION = "上一轮无法确定要调整的日期条件。请说明要调整哪一列，如有新日期请一并给出。";

    /**
     * 识别已经进入补充状态的旧请求。
     */
    private static final String LEGACY_DATE_CLARIFICATION = "上一轮无法确定唯一的日期基准。请说明要调整哪个日期条件，或直接给出查询日期。";

    /**
     * 自然周需要确认原表上的逐日指标。
     */
    private static final String PREVIOUS_WEEK_CLARIFICATION = "请确认上周需要逐日查询的指标。";

    /**
     * 通用业务范围提示也用于识别等待中的旧轮次答复。
     */
    private static final String SCOPE_CLARIFICATION = "你想包含或排除哪些业务范围？";

    /**
     * 排行依据缺失或与绑定冲突时，回到原轮次确认。
     */
    private static final String RANKING_CLARIFICATION = "请确认按哪个维度排名、排序方向和要取的组数。";

    /**
     * 与权限及配置变更协调执行许可。
     */
    private final AuthorizationGuard guard;

    /**
     * 登记租约、进度、执行事实及交付状态。
     */
    private final QueryRequestMapper requests;

    /**
     * 在执行许可落盘前锁定原发起者。
     */
    private final IdentityDirectory users;

    /**
     * 核对与当前轮次绑定的会话和追问。
     */
    private final QueryContext context;

    /**
     * 交付后建立独立解读任务。
     */
    private final QueryExplanations explanations;

    /**
     * 复核原发起人、发布和输出许可。
     */
    private final QueryRunAccess runAccess;

    /**
     * 读取正式索引与可用证据。
     */
    private final QueryCorpus corpus;

    /**
     * 通过原轮次调用固定节点版本。
     */
    private final QueryModels models;

    /**
     * 已编译计划的独立语义和输出复核。
     */
    private final QueryReviews reviews;

    /**
     * 执行与取消已核准的只读 SQL。
     */
    private final QueryJdbc jdbc;

    /**
     * 明确分隔登记执行与返回交付的事务。
     */
    private final TransactionTemplate tx;

    /**
     * 保存类型化运行上下文和执行事实。
     */
    private final JsonCodec json;

    /**
     * 为实际 SQL 和已核实的知识缺口生成各自的防重指纹。
     */
    private final Fingerprints fingerprints;

    /**
     * 组织有权限的候选证据及已确认的查询范围。
     */
    private final QueryEvidenceRetrieval evidenceRetrieval;

    /**
     * 用同一标准核对执行计划的投影和披露范围。
     */
    private final QueryOutput output = new QueryOutput();

    /**
     * 按源执行编号保存本机在途 SQL，用于独立复核和取消。
     */
    private final ConcurrentHashMap<String, Running> running = new ConcurrentHashMap<>();

    /**
     * 当前工作者领取的租约，由独立心跳续租。
     */
    private final ConcurrentHashMap<String, Integer> leases = new ConcurrentHashMap<>();

    /**
     * 领取一个队列轮次，真实查询不阻塞其他模块的后台调度。
     */
    boolean work() {
        try {
            var row = claimNext();
            if (row == null) {
                // 无可领取轮次时由调度器继续按固定间隔观察。
                return false;
            }
            process(row);
            return true;
        } catch (DataAccessException | TransactionException unavailable) {
            // 平台库读写结论未知，由原记录和下一次领取继续核实。
            log.warn("问数台账暂不可确认，异常类={}", unavailable.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 在独立事务里领取一轮，仍核对当前租约和执行代次。
     */
    private Request claimNext() {
        return tx.execute(status -> {
            // 先读取候选编号，只有加锁复核成功的当前轮次才能领取。
            for (String id : requests.candidates()) {
                var next = requests.next(id);
                if (next != null && requests.claim(id, next.runVersion()) == 1) {
                    // 领取与读取权威代次在同一事务内完成。
                    return requests.get(id);
                }
            }
            return null;
        });
    }

    /**
     * 单轮处理绑定本次调度代次，异常不能改写已确认的执行事实。
     */
    private void process(Request row) {
        // 本机旧线程晚于接管线程登记时，继续续租当前代次。
        leases.merge(row.id(), row.runVersion(), Math::max);
        String execution = row.executionState();
        String evidenceSignature = null;
        try {
            // 按台账恢复最后一阶段，否则从尚未执行的状态继续。
            if ("FINALIZING".equals(row.state())) {
                // 业务 JDBC 已返回，进程恢复只做授权交付。
                finish(row);
                return;
            }
            if ("EXECUTING".equals(row.state())) {
                // 已派发的轮次只核实原执行，不再经过生成与派发。
                verifyExecution(row);
                return;
            }
            // 外发前先锁定原用户、当前源与当前规则。
            var rules = runAccess.checked(row).getRules();
            String signature = output.signature(rules);
            String question = row.supplement() == null ? row.question() : row.question() + "\n补充：" + row.supplement();
            output.checkDirectRequest(rules, question);
            evidenceSignature = signature;
            var prepared = preparePlan(row, signature, question, rules);
            if (prepared == null) {
                // 澄清已推入同一轮的等待状态，本次处理无需继续执行。
                return;
            }
            boolean sourceFailed = false;
            try {
                // 即使源端关闭报错，也可能已经完整捕获结果。
                execute(row, signature, prepared, rules);
            } catch (SQLException unavailable) {
                // 转由平台台账区分连接未建立、已派发未知和已捕获。
                sourceFailed = true;
            }
            var latest = requests.get(row.id());
            if (sourceFailed && latest.executionId() == null) {
                // 源端建立或会话验证失败，业务 SQL 未派发。
                stop(row, "TECHNICAL_FAILURE", execution, "SOURCE_CONNECTION_UNAVAILABLE", signature, null);
            } else if ("FINALIZING".equals(latest.state()) && latest.runVersion() == row.runVersion()) {
                // 原工作者仍有交付资格时复核并交付，其他代次可以从同一结果继续。
                finish(latest);
            } else if ("EXECUTING".equals(latest.state())) {
                // JDBC 已返回但平台尚未确认捕获，交还工作线程。
                deferExecution(latest, row.runVersion());
            }
        } catch (QueryFailure failure) {
            // 等待原回执或等价执行结算时放弃本机租约，保留当前轮次。
            if ("RECOVERY_PENDING".equals(failure.state())) {
                // 停止续租并退避，下次领取复用原节点回执并核对派发条件。
                leases.remove(row.id(), row.runVersion());
                requests.deferReceipt(row.id(), row.runVersion());
            } else {
                // 已确立的步骤结论才进入终态。
                String gapKey = failure.gap() == null || evidenceSignature == null
                        ? null
                        : HexFormat.of()
                                .formatHex(fingerprints.command(
                                        "feedback.query.verifiedGap",
                                        Ids.text(row.sourceId()),
                                        List.of(row.userId(), evidenceSignature, failure.gap())));
                stop(row, failure.state(), execution, failure.diagnostic(), evidenceSignature, gapKey, failure.phase());
            }
        } catch (BizIllegalException denied) {
            // 保留原来的撤权、知识不足与技术失败区分。
            stop(
                    row,
                    denied.getStatus() == 403 || denied.getStatus() == 401
                            ? "PERMISSION_DENIED"
                            : denied.getStatus() >= 500 ? "TECHNICAL_FAILURE" : "KNOWLEDGE_INSUFFICIENT",
                    execution,
                    null,
                    evidenceSignature,
                    null);
        } catch (DataAccessException | TransactionException unavailable) {
            // 交由调度边界释放租约，结果以原编号下次再读。
            throw unavailable;
        } catch (RuntimeException failure) {
            String diagnostic = failure instanceof CredentialProtection.Failure credential
                    ? credential.getCode().name()
                    : "QUERY_RUNTIME_FAILURE";
            Request latest = null;
            boolean sameRun = false;
            try {
                // 只采用仍属于本工作代次的台账阶段。
                latest = requests.get(row.id());
                sameRun = latest != null && latest.runVersion() == row.runVersion();
            } finally {
                // 台账读取也失败时保留原异常诊断。记录代码位置，不写异常正文。
                var stack = failure.getStackTrace();
                log.warn(
                        "问数轮次中止，requestId={}，sourceId={}，runVersion={}，phase={}，executionState={}，diagnostic={}，errorType={}，site={}",
                        row.id(),
                        row.sourceId(),
                        row.runVersion(),
                        sameRun ? latest.state() : "UNCONFIRMED",
                        sameRun ? latest.executionState() : "UNCONFIRMED",
                        diagnostic,
                        failure.getClass().getSimpleName(),
                        stack.length == 0 ? "unknown" : stack[0]);
            }
            if (!sameRun) {
                // 台账已移除或轮次已被接管时，由持有当前代次的工作者负责结算。
                return;
            }
            if (latest.executionId() == null) {
                // 本轮尚未取得源端许可时可以按程序失败结束。
                stop(row, "TECHNICAL_FAILURE", execution, diagnostic, evidenceSignature, null);
            } else if ("EXECUTING".equals(latest.state())) {
                // 程序异常不能覆盖已派发事实，继续核实原执行。
                deferExecution(latest, row.runVersion());
            }
        } finally {
            leases.remove(row.id(), row.runVersion());
        }
    }

    /**
     * 固定请求输入、验算检索与计划并核对投影。需要澄清时回到同一轮，交由提问人继续。
     */
    private PreparedPlan preparePlan(Request row, String signature, String question, List<OutputRuleVO> rules) {
        models.requireWorker();
        // 稳定字段规则由编译后的实际投影执行，无需模型猜测平台字段编号。
        boolean onlyFieldRules =
                rules.stream().allMatch(rule -> OutputRuleSupport.protectedColumn(rule.getContent()) != null);
        var frozen = prepare(row, signature, onlyFieldRules);
        var round = frozen.clarifications().size();
        var run = new QueryModels.Run(
                row.id(),
                row.runVersion(),
                round == 0 && row.clarificationCommand() != null ? 1 : round,
                frozen.workflowVersion());
        var flow = new QueryDispatch(models, run);
        var recent = frozen.memory().recent();
        var previous = recent.isEmpty() ? null : recent.get(recent.size() - 1).plan();
        // 在模型外发前完成确定性日历归一，原始接受日同时用于核验回包。
        var calendar = flow.active()
                ? models.calendar(
                                run,
                                new QueryCalendar.Input(
                                        frozen.memory().timeAnchor(), row.question(), row.supplement(), null))
                        .verify(businessDay(frozen.memory()))
                : null;
        // 只把原轮次真正等待的补充类型交给 Python，不能按本轮答复反推问题。
        String reply = replyKind(row);
        QueryHistory.Prior priorInput =
                QueryHistory.Prior.from(previous == null ? null : recent.get(recent.size() - 1));
        var reference = flow.active()
                ? models.history(
                        run,
                        new QueryHistory.Input(row.question(), row.supplement(), reply, calendar, priorInput, null))
                : null;
        boolean asksAnotherMonth = reference != null
                ? reference.kind() == QueryHistory.Kind.ASK_MONTH
                : row.supplement() == null && QueryDates.asksOnlyMonth(row.question());
        var followupMonth = reference != null
                ? reference.month()
                : asksAnotherMonth && previous != null
                        ? QueryDates.followupMonth(row.question(), previous.time())
                        : null;
        if (asksAnotherMonth && followupMonth == null) {
            // 不从其他会话或系统日期猜测未核验的月份和业务口径。
            updateStage(row, "GENERATING");
            waitForAnswer(row, previous == null ? "这个月你想查看哪个指标？" : "请确认要查询的完整年月。");
            return null;
        }
        if (row.supplement() == null
                && previous == null
                && (calendar == null ? QueryDates.needsMonth(question) : calendar.needsMonth())) {
            // 用户只给了日号，月份无法从当前对话唯一确定。
            updateStage(row, "GENERATING");
            waitForAnswer(row, "你说的是哪个月的这一天？");
            return null;
        }
        boolean scopedFollowups = Boolean.TRUE.equals(frozen.scopedFollowups());
        var requestedDay = calendar != null
                ? calendar.day()
                : QueryDates.requestedDay(
                        row.question(), row.supplement(), businessDay(frozen.memory()), scopedFollowups);
        var explicitRange = calendar != null
                ? calendar.range()
                : scopedFollowups && requestedDay == null ? QueryDates.abbreviatedDayRange(question) : null;
        boolean keepsDateFollowup = row.supplement() == null || TABLE_CLARIFICATION.equals(row.clarification());
        boolean clarifiedAdjacentDate = row.supplement() != null
                && (ADJACENT_DATE_CLARIFICATION.equals(row.clarification())
                        || LEGACY_DATE_CLARIFICATION.equals(row.clarification()));
        boolean clarifiedHistoryDate = clarifiedAdjacentDate
                || row.supplement() != null && PREVIOUS_WEEK_CLARIFICATION.equals(row.clarification());
        Integer adjacentDay = reference != null
                ? (reference.kind() == QueryHistory.Kind.ADJACENT ? reference.offset() : null)
                : keepsDateFollowup ? context.adjacentDay(row.question()) : null;
        boolean asksPreviousWeek = reference != null
                ? reference.kind() == QueryHistory.Kind.WEEK
                : frozen.historySummaryRevision() != null
                        && keepsDateFollowup
                        && QueryDates.previousWeekFollowup(row.question());
        if ((adjacentDay != null || asksPreviousWeek) && previous == null) {
            // 纯追问没有上文时先向本人求证，不从别的对话或文档示例猜测。
            updateStage(row, "GENERATING");
            waitForAnswer(row, asksPreviousWeek ? "上周你想查什么指标？请说明要统计的范围。" : "你想查什么数据？请说明统计对象和时间范围。");
            return null;
        }
        Long outputRevision = frozen.outputRevision();
        // 仅替换时间的追问已经确定沿用上一份计划，无需模型再次猜测筛选或分组。
        boolean fixedDate = followupMonth != null
                || Boolean.TRUE.equals(frozen.sharedGoal()) && (adjacentDay != null || asksPreviousWeek);
        // 摘要不会改变接受时间和近期轮次。只有图请求摘要时才领取对应修订。
        var opening = flow.active()
                ? flow.next(
                        Stage.OPEN,
                        Set.of(Action.SUMMARY, Action.UNDERSTAND, Action.RECALL),
                        frozen.memory().earlier().isEmpty() ? null : "EARLIER",
                        fixedDate ? "FIXED" : null)
                : Action.SUMMARY;
        var history = opening == Action.SUMMARY
                ? history(row, signature, frozen, run)
                : new PreparedHistory(frozen.memory(), null);
        var memory = history.memory();
        if (flow.active() && opening == Action.SUMMARY) {
            opening = flow.next(Stage.HISTORY, Set.of(Action.UNDERSTAND, Action.RECALL), fixedDate ? "FIXED" : null);
        }
        if (flow.active() && (opening == Action.RECALL) != fixedDate) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        var retrieval = evidenceRetrieval.retrieveBasis(
                row,
                signature,
                question,
                frozen,
                run,
                memory,
                flow.active() ? opening == Action.RECALL : fixedDate,
                calendar,
                reference);
        if (reference != null
                && !fixedDate
                && previous != null
                && row.supplement() == null
                && hasReferenceClause(row.question(), retrieval.intent())) {
            // 核实回指前缀为用户原话，时间尾句的解释交给同一 Python 工作流。
            var scoped = models.history(
                    run,
                    new QueryHistory.Input(
                            row.question(),
                            null,
                            reply,
                            calendar,
                            priorInput,
                            retrieval.intent().goal().referenceClause()));
            if (scoped.kind() == QueryHistory.Kind.MONTH) {
                reference = scoped;
                followupMonth = scoped.month();
            }
        } else if (reference == null && !fixedDate && previous != null && row.supplement() == null) {
            // 带独立回指的纯换月仍须在下方核对上一轮真实筛选和执行血缘。
            followupMonth = QueryDates.referencedMonth(row.question(), retrieval.intent(), previous.time());
        }
        var shortValue = reference != null
                ? reference.shortValue()
                : row.supplement() == null
                                && previous != null
                                && previous.filters() != null
                                && !previous.filters().isEmpty()
                                && followupMonth == null
                                && !asksPreviousWeek
                                && adjacentDay == null
                        ? QueryRequestedScope.shortFollowupValue(row.question())
                        : null;
        var replacement = shortValue != null
                        && retrieval.bases().stream()
                                .anyMatch(basis ->
                                        QueryRequestedScope.mentionsPreviousDimension(basis, previous, shortValue))
                ? shortValue
                : null;
        boolean ambiguous = retrieval.intent() != null
                && Boolean.TRUE.equals(retrieval.intent().ambiguous());
        boolean edit = retrieval.intent() != null
                && retrieval.intent().goal() != null
                && Boolean.TRUE.equals(retrieval.intent().goal().filterOnly());
        boolean inherited = fixedDate || followupMonth != null || replacement != null || edit && !ambiguous;
        var bindingAction = flow.active()
                ? flow.next(
                        Stage.EVIDENCE,
                        Set.of(Action.PLAN, Action.REUSE, Action.WAIT),
                        ambiguous ? "AMBIGUOUS" : null,
                        inherited ? "INHERIT" : null)
                : null;
        if (flow.active() ? bindingAction == Action.WAIT : replacement == null && followupMonth == null && ambiguous) {
            // 向用户询问真正缺失的条件，同一轮次保留其已经提供的信息。
            updateStage(row, "GENERATING");
            var clarification =
                    switch (Objects.toString(retrieval.intent().ambiguity(), "")) {
                            // 只追问尚未确定的对象或要求。
                        case "METRIC" -> evidenceRetrieval.metricClarification(retrieval.bases());
                        case "RANKING" -> RANKING_CLARIFICATION;
                        case "MEMBERS" -> retrieval.intent().memberPrompt();
                        default -> {
                            // 明确缺少哪个字段时只询问该值，答复可以沿用已确认的原话位置。
                            var missing = QueryEvidenceRetrieval.missingDimension(row.question(), retrieval.intent());
                            yield missing == null
                                    ? SCOPE_CLARIFICATION
                                    : QueryEvidenceRetrieval.dimensionPrompt(missing);
                        }
                    };
            waitForAnswer(row, output.readableClarification(rules, clarification));
            return null;
        }
        var terms = replacement != null || retrieval.intent() == null
                ? null
                : retrieval.intent().conditions();
        var evidenceOrder = retrieval;
        if (reference != null
                && previous != null
                && (inherited
                        || retrieval.intent() != null && retrieval.intent().scopeReference() != null)) {
            // 回指决策只决定是否需要历史，仍须在本人授权下核对原始执行和发布身份。
            var retained = runAccess.asActor(row, () -> {
                runAccess.requireRules(row, signature);
                var usage = context.executionUsage(row, signature, recent.get(recent.size() - 1));
                return corpus.retainHistory(row.sourceId(), frozen.bindings(), retrieval.bases(), usage);
            });
            evidenceOrder =
                    new QueryEvidenceRetrieval.RetrievedBasis(retained, retrieval.modelRevision(), retrieval.intent());
        }
        var scope = evidenceRetrieval.planningScope(row, signature, frozen, memory, evidenceOrder);
        var bases = scope.bases();
        if (bases.isEmpty()) {
            // 定向核对也没有可用依据，不凭空断言治理事实缺失。
            throw QueryFailure.evidence(false);
        }
        // 短答已经指向上轮同一物理筛选时，不再将它的一部分当作另一个待补回指。
        var dimension = replacement != null || retrieval.intent() == null
                ? null
                : retrieval.intent().scopeReference();
        var referencePrompt = dimension == null
                ? null
                : output.readableClarification(rules, QueryEvidenceRetrieval.dimensionPrompt(dimension));
        boolean isReferenceReply = referencePrompt != null && referencePrompt.equals(row.clarification());
        var answered = dimension == null || terms == null
                ? null
                : terms.stream()
                        .filter(term -> QueryRequestedScope.answersReference(
                                term, row.supplement(), dimension, isReferenceReply))
                        .findFirst()
                        .orElse(null);
        QueryRequestedScope.ReferencedFilter referenced = null;
        if (dimension != null && answered == null) {
            // 只有经过本轮权限核验的实际执行记录，才可提供沿用的筛选值。
            var prior = previous == null ? null : recent.get(recent.size() - 1);
            var usage =
                    prior == null ? null : runAccess.asActor(row, () -> context.executionUsage(row, signature, prior));
            referenced = flow.active()
                    ? QueryRequestedScope.authorizedReference(
                            bases, prior, usage, dimension, input -> models.reference(run, input))
                    : QueryRequestedScope.resolveReference(bases, prior, usage, dimension);
            if (referenced == null) {
                updateStage(row, "GENERATING");
                waitForAnswer(row, referencePrompt);
                return null;
            }
        }
        var intent = terms == null ? null : retrieval.intent();
        var goal = intent == null ? null : intent.goal();
        var evidence = bases.stream()
                .map(basis -> QueryRequestedScope.snippet(basis, goal, frozen.workflowVersion()))
                .toList();
        updateStage(row, "GENERATING");
        long generation = frozen.generationRevision();
        Long usedRepair = null;
        String planningQuestion = requestedDay == null ? question : withBusinessDate(question, requestedDay.toString());
        if (explicitRange != null) {
            // 规划和核对使用同一组已经从原文确定的日期边界。
            planningQuestion = withBusinessDate(planningQuestion, explicitRange.start() + " 至 " + explicitRange.end());
        }
        if (dimension != null) {
            // 补足实际回指的维度和值，仍保留原问的指标、日期和展示要求。
            planningQuestion = withScopeValue(
                    planningQuestion, dimension, answered == null ? referenced.value() : answered.value());
        }
        if (calendar != null
                && calendar.kind() == QueryCalendar.Kind.MODEL
                && goal != null
                && goal.qualifier() != null) {
            // 只消解与已明确度量限定冲突的月份，不允许改动单日或已定区间。
            var refined = models.calendar(
                            run,
                            new QueryCalendar.Input(
                                    memory.timeAnchor(), row.question(), row.supplement(), goal.qualifier()))
                    .verify(businessDay(memory));
            if (refined.kind() == QueryCalendar.Kind.MONTH) {
                calendar = refined;
            }
        }
        var requestedComparison =
                calendar != null ? calendar.comparison() : QueryDates.monthComparison(question, businessDay(memory));
        if (requestedComparison != null) {
            // 模型确定同一指标；实际两个月份、差额和涨跌由服务端绑定。
            planningQuestion = withBusinessDate(
                    planningQuestion,
                    "基准月 " + requestedComparison.base() + "，对比月 " + requestedComparison.target() + "，两个月分别汇总");
        }
        // 只在恢复旧版任务时保留当时的复核入参。新任务不按问题类型丢弃目标。
        var scopeIntent = Boolean.TRUE.equals(frozen.sharedGoal())
                        || goal != null && (goal.ranked() || goal.memberCount() != null)
                ? intent
                : null;
        var month = calendar != null
                ? calendar.month()
                : QueryDates.requestedMonth(question, businessDay(memory), goal == null ? null : goal.qualifier());
        var dates = new QueryDates.DateSelection(requestedDay, explicitRange, month, calendar, reference);
        if (month != null) {
            // 规划使用相同请求锚点换算的年月，原话仍独立用于意图、参数和语义核对。
            planningQuestion += "\n已核对的统计月份：" + month + "。";
        }
        QueryProtocol.Plan proposed;
        boolean followsWeek = asksPreviousWeek;
        boolean filterOnly = goal != null && Boolean.TRUE.equals(goal.filterOnly());
        if (filterOnly
                && (previous == null
                        || terms == null
                        || terms.isEmpty()
                        || goal.ranked()
                        || goal.measure() != null
                        || goal.dimension() != null
                        || goal.axis() != null
                        || goal.subset() != null
                        || goal.memberCount() != null
                        || dimension != null
                        || requestedDay != null
                        || month != null
                        || explicitRange != null
                        || requestedComparison != null
                        || row.supplement() != null)) {
            // 编辑不得冒充新问题，也不能忽略同时要求改变的日期或输出。
            waitForAnswer(row, SCOPE_CLARIFICATION);
            return null;
        }
        if (flow.active() && (inherited != (bindingAction == Action.REUSE) || !inherited && ambiguous)) {
            // 不允许跳过缺项、猜测新问题的历史计划，或把已确认的承接改成新查询。
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        boolean generated = flow.active()
                ? bindingAction == Action.PLAN
                : !filterOnly && adjacentDay == null && !followsWeek && followupMonth == null && replacement == null;
        if (generated) {
            // 只有当前回执携带原话条件时才向规划传递目标和筛选，历史输入保持原状。
            verifyEarlier(row, signature, memory);
            proposed = models.plan(
                    run,
                    generation,
                    QueryModels.MODEL_TIMEOUT_SECONDS,
                    planningQuestion,
                    evidence,
                    rules,
                    memory,
                    intent);
        } else {
            // 沿用上一轮已核验的计划，在编译每份候选时落实新条件。
            proposed = previous;
        }
        var answer = goal == null ? null : goal.answer();
        boolean mixed = answer != null && answer.mode() == QueryProtocol.AnswerMode.MIXED;
        if (answer != null
                && ("READY".equals(proposed.decision()) || "KNOWLEDGE".equals(proposed.decision()))
                && ("KNOWLEDGE".equals(proposed.decision()) != (answer.mode() == QueryProtocol.AnswerMode.KNOWLEDGE))) {
            // 原意与所选答复类型不符。不能用定义替代数值，或把查定义变成查业务库。
            throw QueryFailure.planTargetMismatch();
        }
        switch (proposed.decision()) {
            case "READY" -> {
                // 即使模型误选了可执行的单个数量，也不能代替用户请求的复合运算。
                proposed = checkCalculation(answer, question, proposed, requestedComparison != null);
            }
            case "CLARIFY" -> {
                // 缺少改变业务结果的条件时，暂停在原轮次。
                waitForAnswer(row, output.readableClarification(rules, proposed.clarification()));
                return null;
            }
            case "KNOWLEDGE" -> {
                // 只从已核验的正式依据取原文，这条分支不会创建业务库连接。
                if (!QueryProtocol.structured(frozen.workflowVersion()) || !generated) {
                    throw QueryFailure.planTargetMismatch();
                }
                deliverKnowledge(row, run, frozen, question, bases, proposed, memory, scopeIntent);
                return null;
            }
            case "DENIED" -> throw QueryFailure.denied();
            case "NO_KNOWLEDGE" -> {
                // 已知的运算限制提供独立说明，其他情况保留原知识缺口。
                checkCalculation(answer, question, proposed, requestedComparison != null);
                throw QueryFailure.evidence(true);
            }
            case "OUT_OF_SCOPE" -> throw new QueryFailure("OUT_OF_SCOPE");
            default -> throw QueryFailure.technical();
        }
        runAccess.requireRules(row, signature);
        HistoricalFollowup historicalFollowup = null;
        var timeCompiler = new QuerySql();
        boolean keepsPastDates = filterOnly
                || (reference != null
                        ? reference.kind() == QueryHistory.Kind.KEEP_DATE
                                || reference.kind() == QueryHistory.Kind.KEEP_SCOPE
                        : timeCompiler.keepsBusinessDay(question));
        boolean changesConfirmedDate = followupMonth != null
                || (reference != null
                        ? reference.kind() == QueryHistory.Kind.CHANGE_DATE
                        : clarifiedHistoryDate || !keepsPastDates && timeCompiler.keepsOtherConditions(question));
        if (previous != null
                && (adjacentDay != null
                        || followsWeek
                        || changesConfirmedDate
                        || keepsPastDates
                        || replacement != null)) {
            // 在当前发起者权限下读取冻结历史轮次的实际血缘。
            var prior = recent.get(recent.size() - 1);
            var usage = runAccess.asActor(row, () -> context.executionUsage(row, signature, prior));
            if (usage == null) {
                // 旧轮次缺少血缘，无法仅凭逻辑字段确定原查询对象。
                throw QueryFailure.knowledge();
            }
            var offset = adjacentDay;
            if (reference != null) {
                offset = reference.offset();
            } else if (clarifiedAdjacentDate && !timeCompiler.requestsDate(row.supplement())) {
                // 用户只选了日期列，保留原追问的相邻日偏移。
                offset = context.adjacentDay(row.question());
            }
            historicalFollowup = new HistoricalFollowup(
                    previous, offset, followsWeek, changesConfirmedDate, followupMonth, replacement, usage, filterOnly);
        }
        QueryCandidate checked;
        try {
            // 先尝试按当前观测结构核验生成参数。
            checked = compile(
                    scope,
                    proposed,
                    historicalFollowup,
                    memory,
                    question,
                    row,
                    intent,
                    dates,
                    referenced,
                    answered == null ? null : dimension,
                    signature);
        } catch (QueryFailure invalid) {
            // 仅明确的参数类型不合适才允许在原轮次修订。
            if (!generated || !invalid.parameterMismatch()) {
                // 已验证历史上的日期追问无需再次生成业务条件。
                throw invalid;
            }
            // 新任务使用已冻结的修正节点，旧快照依原生成修订恢复同一个检查点。
            long repair = frozen.repairRevision() == null ? generation : frozen.repairRevision();
            if (flow.active()
                    && flow.next(
                                    Stage.INVALID,
                                    Set.of(Action.REPAIR, Action.STOP),
                                    "PARAMETER_MISMATCH",
                                    repair == 0 ? null : "REPAIR_AVAILABLE")
                            == Action.STOP) {
                throw repair == 0 ? QueryFailure.modelUnavailable() : invalid;
            }
            if (repair == 0) {
                // 缺少独立修正配置时不替用户改用其他节点的模型。
                throw QueryFailure.modelUnavailable();
            }
            evidenceRetrieval.verifyHistory(row, signature, memory);
            var revised = models.repairParameter(
                    run,
                    repair,
                    QueryModels.MODEL_TIMEOUT_SECONDS,
                    planningQuestion,
                    evidence,
                    rules,
                    proposed,
                    memory,
                    scopeIntent);
            usedRepair = repair;
            runAccess.requireRules(row, signature);
            checked = compile(
                    scope,
                    checkCalculation(answer, question, revised, requestedComparison != null),
                    historicalFollowup,
                    memory,
                    question,
                    row,
                    intent,
                    dates,
                    referenced,
                    answered == null ? null : dimension,
                    signature);
        }
        if (checked == null) {
            // 日期或物理表有歧义时已暂停本轮。
            return null;
        }
        var plan = checked.plan();
        var basis = checked.basis();
        var compiled = checked.compiled();
        if (generated) {
            // 各候选及参数修正共用最终公式检查。仅替换日期或单个旧值的追问沿用已验证计划。
            timeCompiler.requireShareEvidence(basis, plan, question, goal);
        }
        if (!"VALUES".equals(plan.operation())
                && !QueryMetricOutput.agreesWithQuestion(question, checked, bases, goal)) {
            if (answer != null) {
                // 已核实的意图与编译结果不一致属于计划冲突，不能让用户重复提供条件。
                throw QueryFailure.technical("QUERY_SEMANTIC_MISMATCH");
            }
            // 只询问需要确认的含义，不展示候选名称、具体业务值或未经授权的表列。
            waitForAnswer(row, "请确认要统计的指标，以及需要合计还是按哪个维度分组。");
            return null;
        }
        if (!compiled.verifiesUnit() && !"VALUES".equals(plan.operation())) {
            // 固定单位在进入独立复核及派发前必须与用户明确要求的输出单位相容。
            QueryMetricOutput.checkFixedUnit(question, checked, goal);
        }
        var confirmedMonthFilter = timeCompiler.confirmedMonthFilter(basis, plan, month);
        if (requestedComparison != null) {
            // 复核应覆盖实际两期的归属，而非只接受一个跨度合计。
            if (!requestedComparison.equals(QueryMonthComparison.from(plan.time()))) {
                throw QueryFailure.knowledge();
            }
            question = withBusinessDate(
                    question,
                    "基准月 " + requestedComparison.base()
                            + "，对比月 " + requestedComparison.target()
                            + "；分别汇总同一指标，差额为对比月减基准月，涨跌幅以基准月的值为分母");
        } else if (filterOnly) {
            // 复核以实际编辑和上轮计划核对本次有效范围，不要求再次说出未修改的值。
            question = withBusinessDate(question, "沿用上一轮已核实的指标、时间和分组，仅应用本轮明确的筛选变更");
        } else if (replacement != null) {
            // 告知复核本轮只替换了经发布映射核实的条件，仍检查原指标、时段和基数。
            String confirmed = question + "\n本轮只将上一轮同源筛选替换为「" + replacement + "」，月份、比较基准、指标公式及其余条件继续采用前一轮已核验口径。";
            question = confirmed.length() <= 1210 ? confirmed : question;
        } else if (followupMonth != null) {
            // 短追问不要求重说指标或筛选，复核读取原口径和已换成的新自然月。
            question = withBusinessDate(question, followupMonth + "，沿用同源前一轮的指标和筛选，仅切换月份");
        } else if (followsWeek) {
            // 核验用户原话之后，再把实际编译出的自然周范围提供给独立复核。
            question = withBusinessDate(
                    question, plan.time().start() + " 至 " + plan.time().end() + "，按日查询");
        } else if (historicalFollowup != null
                && plan.time() != null
                && (!historicalFollowup.changesConfirmedDate() || historicalFollowup.adjacentDay() != null)) {
            // 只有由历史执行或服务端计算的时间才能标为已确认。
            var time = plan.time();
            String range = time.start().equals(time.end()) ? time.start() : time.start() + " 至 " + time.end();
            question = withBusinessDate(question, range);
        } else if (requestedDay != null) {
            // 复核使用独立解析的用户日期，错填的草案值不会成为确认提示。
            question = withBusinessDate(question, requestedDay.toString());
        } else if (explicitRange != null
                && plan.time() != null
                && explicitRange.start().toString().equals(plan.time().start())
                && explicitRange.end().toString().equals(plan.time().end())) {
            // 仅当实际计划采用完整区间时，才给独立审核标记为已确认。
            question = withBusinessDate(question, explicitRange.start() + " 至 " + explicitRange.end());
        } else if (month != null
                && (plan.time() != null
                                && month.atDay(1).toString().equals(plan.time().start())
                                && month.atEndOfMonth()
                                        .toString()
                                        .equals(plan.time().end())
                        || confirmedMonthFilter != null && plan.filters().contains(confirmedMonthFilter))) {
            // 复核沿用服务端已绑定的自然月，不从示例日期重新解释相对月份。
            question = withBusinessDate(question, month.atDay(1) + " 至 " + month.atEndOfMonth());
        }
        if (dimension != null) {
            // 同一范围依据也进入独立语义核对。
            question = withScopeValue(question, dimension, answered == null ? referenced.value() : answered.value());
        }
        output.checkProjection(rules, basis, compiled.projection());
        output.checkDisclosure(rules, basis.binding().title(), compiled.scope());
        if (mixed) {
            // 正文和数字必须来自同一实际章节，不能拿另一个章节拼凑解释。
            if (basis.composed() || basis.text() == null || basis.text().isBlank()) {
                throw QueryFailure.evidence(true);
            }
            output.checkProjection(rules, basis, List.copyOf(basis.fields().values()));
            output.checkDisclosure(rules, basis.text());
        }
        updateStage(row, "CHECKING");
        long semantic = frozen.semanticRevision();
        verifyEarlier(row, signature, memory);
        var chosenEvidence = QueryRequestedScope.snippet(basis, goal, frozen.workflowVersion());
        var review = new QueryModels.Review(question, List.of(chosenEvidence), rules, plan, memory);
        var selection = checked.selection();
        Runnable outputReview = !flow.dualReview(outputRevision)
                ? null
                : () -> {
                    // 独立线程在外发前使用原发起者核实当前授权、输出规则和历史依据。
                    evidenceRetrieval.verifyHistory(row, signature, memory);
                    if (!"ALLOW"
                            .equals(models.check(
                                    run,
                                    "output",
                                    outputRevision,
                                    QueryModels.MODEL_TIMEOUT_SECONDS,
                                    review,
                                    null,
                                    mixed ? scopeIntent : null))) {
                        // 没有明确披露许可就不进入源端。
                        throw QueryFailure.denied();
                    }
                };
        reviews.requireAllowed(
                () -> {
                    // 两个节点读取同一份已编译计划，语义复核继续使用原候选证据。
                    String decision;
                    try {
                        decision = models.check(
                                run,
                                "semantic",
                                semantic,
                                QueryModels.MODEL_TIMEOUT_SECONDS,
                                review,
                                selection,
                                scopeIntent);
                    } catch (QueryFailure failure) {
                        if (!"MODEL_SEMANTIC_RESPONSE_INVALID".equals(failure.diagnostic())
                                || flow.active()
                                        && flow.next(
                                                        Stage.REVIEW_ERROR,
                                                        Set.of(Action.STOP, Action.RETRY_REVIEW),
                                                        "FORMAT_CONFIRMED")
                                                != Action.RETRY_REVIEW) {
                            // 结果未知或其他故障保留原轮次的核实路径。
                            throw failure;
                        }
                        // 格式失败的重新复核仍核对取消、租约、发布、权限和历史。
                        runAccess.verifyBinding(
                                row,
                                basis.binding().id(),
                                signature,
                                basis.source().configurationId());
                        verifyEarlier(row, signature, memory);
                        decision = models.check(
                                run,
                                "semantic-retry",
                                semantic,
                                SEMANTIC_RETRY_SECONDS,
                                review,
                                selection,
                                scopeIntent);
                    }
                    if (!"ALLOW".equals(decision)) {
                        // 明确的语义冲突进入技术反馈，缺少证据保持知识不足。
                        throw QueryFailure.review(decision);
                    }
                },
                outputReview);

        var revisions = new ArrayList<String>();
        if (history.modelRevision() != null) {
            // 仅把实际采用的摘要模型修订写入这轮执行依据。
            revisions.add(Ids.text(history.modelRevision()));
        }
        if (frozen.intentRevision() != null) {
            // 新版请求先完成了独立问题理解，将其实际修订纳入同轮审计。
            revisions.add(Ids.text(frozen.intentRevision()));
        }
        if (retrieval.modelRevision() != null) {
            // 审计只登记实际采用的候选次序对应的固定修订。
            revisions.add(Ids.text(retrieval.modelRevision()));
        }
        if (generated) {
            // 这轮确实调用了规划节点，审计记录应包含实际模型版本。
            revisions.add(Ids.text(generation));
        }
        if (usedRepair != null) {
            // 修正使用独立修订，记录实际网络调用所用配置。
            revisions.add(Ids.text(usedRepair));
        }
        revisions.add(Ids.text(semantic));
        if (outputRevision != null) {
            // 只有需要且外发了独立输出核对时才登记。
            revisions.add(Ids.text(outputRevision));
        }
        var reasoning = new Reasoning(
                basis.evidence(),
                compiled.sql(),
                compiled.projection(),
                revisions,
                plan,
                basis.source().configurationId(),
                mixed ? Boolean.TRUE : null);
        var contextIds = new ArrayList<>(checked.parameterUse().contextRequestIds());
        if (checked.usesHistoricalScope()) {
            // 实际沿用上轮计划或日期时登记确切轮次。
            contextIds.add(recent.get(recent.size() - 1).requestId());
        }
        if (referenced != null && !contextIds.contains(referenced.previous().requestId())) {
            // 授权和审计仍能定位实际提供筛选参数的历史轮次。
            contextIds.add(referenced.previous().requestId());
        }
        var parameterBases = new ArrayList<QueryCorpus.Basis>();
        if (checked.parameterUse().published()) {
            // 编译时以正式片段核验了实际使用的参数。
            parameterBases.add(basis);
        }
        var usage = compiled.usage().withBasis(basis, parameterBases, contextIds);
        return new PreparedPlan(basis, compiled, reasoning, usage, referenced == null ? null : referenced.previous());
    }

    /**
     * 只标记平台生成的既有追问类型，用户答复不得更改该身份。
     */
    private String replyKind(Request row) {
        if (row.supplement() == null) {
            return "NONE";
        }
        if (TABLE_CLARIFICATION.equals(row.clarification())) {
            return "TABLE";
        }
        if (ADJACENT_DATE_CLARIFICATION.equals(row.clarification())
                || LEGACY_DATE_CLARIFICATION.equals(row.clarification())) {
            return "ADJACENT";
        }
        return PREVIOUS_WEEK_CLARIFICATION.equals(row.clarification()) ? "WEEK" : "OTHER";
    }

    /**
     * 回指不能隐去额外条件、名单或排名。
     */
    private boolean hasReferenceClause(String question, QueryProtocol.Intent intent) {
        if (intent == null
                || intent.scopeReference() == null
                || intent.goal() == null
                || intent.conditions() == null
                || !intent.conditions().isEmpty()
                || intent.ambiguity() != null && !"SCOPE".equals(intent.ambiguity())) {
            return false;
        }
        var prefix = intent.goal().referenceClause();
        return prefix != null
                && question.strip().startsWith(prefix)
                && prefix.endsWith(intent.scopeReference())
                && !intent.goal().ranked()
                && intent.goal().memberCount() == null;
    }

    /**
     * 旧意图不得因协议变化跳过既有保护，结构化目标则直接校验运算。
     */
    private QueryProtocol.Plan checkCalculation(
            QueryProtocol.AnswerIntent answer, String question, QueryProtocol.Plan plan, boolean comparingMonths) {
        return answer == null
                ? QueryCalculation.check(question, plan, comparingMonths)
                : QueryCalculation.verify(answer.calculations(), plan, comparingMonths);
    }

    /**
     * 只允许模型定位唯一正式章节。语义和输出审核读取相同原文，持久化仅保存版本和章节定位。
     */
    private void deliverKnowledge(
            Request row,
            QueryModels.Run run,
            RunInput frozen,
            String question,
            List<Basis> bases,
            QueryProtocol.Plan plan,
            QueryProtocol.Memory memory,
            QueryProtocol.Intent intent) {
        if (plan.section() == null
                || plan.section() < 0
                || plan.operation() != null
                || plan.time() != null
                || plan.grouping() != null
                || plan.metric() != null
                || plan.unit() != null
                || plan.clarification() != null
                || plan.fields() == null
                || !plan.fields().isEmpty()
                || plan.filters() == null
                || !plan.filters().isEmpty()) {
            throw QueryFailure.planTargetMismatch();
        }
        var matches = bases.stream()
                .filter(item -> !item.composed()
                        && item.ordinal() == plan.section()
                        && Ids.text(item.binding().id()).equals(plan.binding()))
                .toList();
        if (matches.size() != 1
                || !frozen.bindings().contains(matches.get(0).binding().id())) {
            throw QueryFailure.planTargetMismatch();
        }
        var basis = matches.get(0);
        if (basis.text() == null || basis.text().isBlank()) {
            throw QueryFailure.knowledge();
        }
        updateStage(row, "CHECKING");
        long binding = basis.binding().id();
        var configuration = basis.source().configurationId();
        var rules = runAccess.verifyBinding(row, binding, frozen.signature(), configuration);
        // 整节披露涉及全部引用字段，不能沿用只检查一列的投影。
        output.checkProjection(rules, basis, List.copyOf(basis.fields().values()));
        output.checkDisclosure(rules, basis.binding().title(), basis.text());
        var snippet = QueryRequestedScope.snippet(basis, null, frozen.workflowVersion());
        var review = new QueryModels.Review(question, List.of(snippet), rules, plan, memory);
        var revisions = new ArrayList<String>();
        revisions.add(Ids.text(frozen.generationRevision()));
        revisions.add(Ids.text(frozen.semanticRevision()));
        verifyEarlier(row, frozen.signature(), memory);
        if (!"ALLOW"
                .equals(models.check(
                        run,
                        "semantic",
                        frozen.semanticRevision(),
                        QueryModels.MODEL_TIMEOUT_SECONDS,
                        review,
                        null,
                        intent))) {
            throw QueryFailure.knowledge();
        }
        if (new QueryDispatch(models, run).dualReview(frozen.outputRevision())) {
            // 自由文本规则必须针对拟披露正文重新审核。
            runAccess.verifyBinding(row, binding, frozen.signature(), configuration);
            if (!"ALLOW"
                    .equals(models.check(
                            run,
                            "output",
                            frozen.outputRevision(),
                            QueryModels.MODEL_TIMEOUT_SECONDS,
                            review,
                            null,
                            null))) {
                throw QueryFailure.denied();
            }
            revisions.add(Ids.text(frozen.outputRevision()));
        }
        tx.executeWithoutResult(status -> {
            guard.lockShared();
            runAccess.verifyBinding(row, binding, frozen.signature(), configuration);
            var reasoning = new Reasoning(basis.evidence(), null, List.of(), revisions, plan, configuration);
            if (requests.deliverKnowledge(
                            row.id(), row.runVersion(), binding, frozen.signature(), json.write(reasoning))
                    != 1) {
                // 取消、租约过期或状态变化均不能交付。
                throw QueryFailure.technical();
            }
        });
    }

    /**
     * 执行之前在独立事务内记录唯一执行许可，源端只接收已核准的只读计划。
     */
    private void execute(Request row, String signature, PreparedPlan prepared, List<OutputRuleVO> rules)
            throws SQLException {
        var basis = prepared.basis();
        var compiled = prepared.compiled();
        long binding = basis.binding().id();
        var executionFingerprint = fingerprints.command(
                "query.execute", Ids.text(row.sourceId()), List.of(compiled.sql(), compiled.parameters()));
        String executionId = UUID.randomUUID().toString();
        var captureAttempted = new AtomicBoolean();
        running.put(executionId, new Running(row, binding, signature));
        try {
            // 从登记许可到源端返回，取消只命中本次实际执行。
            jdbc.execute(
                    basis.source(),
                    executionId,
                    compiled,
                    session -> tx.executeWithoutResult(status -> {
                        // 先锁定原用户，登记执行许可后才向源端发送。
                        guard.lockShared();
                        users.lockAccount(row.userId());
                        runAccess.verifyBinding(
                                row, binding, signature, basis.source().configurationId());
                        if (prepared.referencedTurn() != null) {
                            // 使用历史条件的资格在派发锁内再次确认。
                            var proof = runAccess.asActor(
                                    row, () -> context.executionUsage(row, signature, prepared.referencedTurn()));
                            if (proof == null) {
                                throw QueryFailure.knowledge();
                            }
                        }
                        var equivalent = requests.unresolvedEquivalentExecution(
                                row.userId(),
                                row.sourceId(),
                                executionFingerprint,
                                row.id(),
                                QueryJdbc.MAX_QUERY_SECONDS);
                        if (equivalent != null) {
                            // 先等正常运行的等价执行结算，随后在原轮次重新核验派发资格。
                            if (equivalent.canWait()) {
                                if (row.runVersion() == 1) {
                                    // 首次让出许可保留关联身份，续查时不重复记录。
                                    log.info("等价问数等待派发，requestId={}，blockingRequestId={}", row.id(), equivalent.id());
                                }
                                throw new QueryFailure("RECOVERY_PENDING");
                            }
                            // 超时或结果未核实的等价执行继续占用指纹，使用专门诊断。
                            throw QueryFailure.step("EXECUTING", "QUERY_EQUIVALENT_EXECUTION_UNRESOLVED");
                        }
                        if (requests.permit(new Permit(
                                        row.id(),
                                        row.runVersion(),
                                        executionId,
                                        binding,
                                        signature,
                                        json.write(prepared.reasoning()),
                                        executionFingerprint,
                                        json.write(prepared.usage()),
                                        json.write(session)))
                                != 1) {
                            throw new QueryFailure("USER_CANCELLED");
                        }
                    }),
                    data -> {
                        // JDBC 关闭前保存已完整读取的结果，原执行编号保持不变。
                        try {
                            // 按实际派发的比较口径固定展示顺序，缺月保留空值。
                            var periods = QueryMonthComparison.from(
                                    prepared.reasoning().plan().time());
                            if (periods != null) {
                                periods.orderRows(data);
                            }
                            if (compiled.verifiesUnit()) {
                                // 动态单位取源端核验值，明确不相容时不捕获结果。
                                QueryMetricOutput.checkMeasured(
                                        prepared.reasoning().plan().unit(),
                                        row.question(),
                                        row.supplement(),
                                        data.getUnit());
                            }
                            // 输出限制核验通过前不把业务数据写入平台库。
                            output.checkResult(rules, data, json);
                        } catch (BizIllegalException denied) {
                            // 源端已成功返回，轮次因输出限制结束。
                            stop(row, "PERMISSION_DENIED", "SUCCEEDED", null, signature, null);
                            return true;
                        }
                        return capture(row.id(), executionId, json.write(data), captureAttempted.getAndSet(true));
                    });
        } finally {
            // 并行接管或其他轮次不会清除原执行的取消句柄。
            running.remove(executionId);
        }
    }

    /**
     * 写入回包不明时先读原台账，已捕获则继续，尚未捕获则用同一编号补写。
     */
    private boolean capture(String id, String execution, String data, boolean retry) {
        if (!retry) {
            // 首次捕获直接提交；回包不明或未修改记录时先回读再写。
            try {
                if (requests.capture(id, execution, data) == 1) {
                    // 持久化原执行的第一份完整结果。
                    return true;
                }
            } catch (DataAccessException | TransactionException unavailable) {
                // 写入异常既可能是未提交，也可能是提交后丢失回包。
            }
        }
        try {
            var original = requests.byExecution(id, execution);
            if (original == null || !"EXECUTING".equals(original.state()) || original.result() != null) {
                // 已持久化或该执行已由权威台账结算，不再重复写入。
                return true;
            }
            return requests.capture(id, execution, data) == 1;
        } catch (DataAccessException | TransactionException unavailable) {
            // 原数据仍由执行进程持有，等待台账可读后再次确认。
            return false;
        }
    }

    /**
     * 接管前先读取平台台账，再从独立连接核实原源会话。
     */
    private void verifyExecution(Request row) {
        var original = requests.byExecution(row.id(), row.executionId());
        if (original == null || original.runVersion() != row.runVersion()) {
            // 只有本次领取的原执行允许继续核实。
            return;
        }
        if ("FINALIZING".equals(original.state())) {
            // 已捕获之后仍由交付路径核对当前授权和取消。
            finish(original);
            return;
        }
        if (!"EXECUTING".equals(original.state())) {
            // 其他代次已完成结算。
            return;
        }
        if (!sourceStopped(original)) {
            // 原会话仍在或无法可靠观察时，停止请求仍留在本轮等待。
            deferExecution(original, original.runVersion());
            return;
        }

        var latest = requests.byExecution(row.id(), row.executionId());
        if (latest == null || latest.runVersion() != row.runVersion()) {
            // 台账由新代次继续核实。
            return;
        }
        if ("FINALIZING".equals(latest.state())) {
            // 会话关闭前的迟到结果仍可交付。
            finish(latest);
        } else {
            // 结算与可能在途的捕获相互排斥，保持原执行编号。
            requests.finishMissing(latest.id(), latest.runVersion(), latest.executionId());
        }
    }

    /**
     * 只有原实例和会话已被独立证据确认为结束时才允许收尾。
     */
    private boolean sourceStopped(Request row) {
        if (row.sourceSession() == null || jdbc.isInFlight(row.executionId())) {
            // 旧轮次缺少原会话身份，本机读取或回写仍在进行时也继续等待。
            return false;
        }
        try {
            var settings = json.read(row.reasoning(), Reasoning.class);
            var session = json.read(row.sourceSession(), Session.class);
            return jdbc.isStopped(row.sourceId(), settings.configuration(), session);
        } catch (SQLException | RuntimeException unavailable) {
            // 原实例变化或探针失败时证据不足，保留防重。
            log.debug(
                    "原查询源会话暂不可核实，requestId={}，异常类={}",
                    row.id(),
                    unavailable.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 退避等待结果或原会话，执行许可保持一次性。
     */
    private void deferExecution(Request row, int run) {
        leases.remove(row.id(), run);
        requests.verifyExecution(row.id(), run, row.executionId());
    }

    /**
     * 只有用户仍有未明确范围时才继续追问。已核实答复无法绑定属于计划失败。
     */
    private void requestScope(Request row, QueryProtocol.Intent intent) {
        if (intent != null && Boolean.TRUE.equals(intent.resolvesClarification())) {
            throw QueryFailure.technical("QUERY_BINDING_CONFLICT");
        }
        waitForAnswer(row, SCOPE_CLARIFICATION);
    }

    /**
     * 基于原轮次的澄清使用同一等待和取消检查。
     */
    private void waitForAnswer(Request row, String text) {
        if (text == null || text.isBlank() || requests.waitForAnswer(row.id(), row.runVersion(), text.strip()) != 1) {
            // 只接受当前代次且仍处于可澄清状态的请求。
            throw QueryFailure.knowledge();
        }
    }

    /**
     * 将服务端由本人上文解出的日期送审，实际问题显示仍用用户原话。
     */
    private String withBusinessDate(String question, String day) {
        String clarified = question + "\n系统确认的查询业务日期：" + day + "。";
        return clarified.length() <= 1210 ? clarified : question;
    }

    /**
     * 为模型补充实际回指的业务维度和取值，保留原话及接口长度限制。
     */
    private String withScopeValue(String question, String dimension, String value) {
        var clarified = question + "\n本轮筛选维度和取值：" + dimension + "为" + value + "。";
        return clarified.length() <= 1210 ? clarified : question;
    }

    /**
     * 只在同一发布中查找候选。计划指定的指标存在时，只匹配其确切依据。
     */
    private List<QueryCorpus.Basis> matchingBases(Scope scope, QueryProtocol.Plan plan) {
        if (plan == null || !"READY".equals(plan.decision()) || plan.fields() == null) {
            // 缺失候选不能携带到业务数据库。
            throw QueryFailure.knowledge();
        }
        var sameBinding = scope.bases().stream()
                .filter(value -> Ids.text(value.binding().id()).equals(plan.binding()))
                .toList();
        if (!scope.requiredObjects().isEmpty()) {
            // 已提供限定证据后，模型选用其他发布或不在证据内的表属于规划错误。
            var tables = sameBinding.stream()
                    .flatMap(basis -> basis.tables().keySet().stream())
                    .collect(Collectors.toSet());
            if (sameBinding.isEmpty()
                    || plan.fields().stream().anyMatch(field -> field != null && !tables.contains(field.table()))
                    || plan.filters() != null
                            && plan.filters().stream()
                                    .anyMatch(filter -> filter != null
                                            && filter.field() != null
                                            && !tables.contains(filter.field().table()))
                    || plan.time() != null
                            && plan.time().field() != null
                            && !tables.contains(plan.time().field().table())
                    || plan.grouping() != null
                            && plan.grouping().field() != null
                            && !tables.contains(plan.grouping().field().table())) {
                // 不能把错表提议作为发布知识缺口上报。
                throw QueryFailure.planTargetMismatch();
            }
        }
        var named = !"VALUES".equals(plan.operation())
                        && plan.metric() != null
                        && !plan.metric().isBlank()
                ? sameBinding.stream()
                        .filter(basis -> basis.facts().values().stream()
                                .anyMatch(
                                        fact -> "METRIC".equals(fact.getTarget().getKind())
                                                && plan.metric().equals(fact.getLabel())))
                        .toList()
                : List.<QueryCorpus.Basis>of();
        var matching = (named.isEmpty() ? sameBinding : named)
                .stream()
                        .filter(value -> plan.fields().stream().allMatch(value.labels()::containsKey))
                        .filter(value -> plan.grouping() == null
                                || plan.grouping().field() != null
                                        && value.labels()
                                                .containsKey(plan.grouping().field()))
                        .toList();
        if (matching.isEmpty() && !named.isEmpty()) {
            // 原片段能独立支持时不扩大依据范围。只在已授权、已重排的同版候选中补分组。
            matching = QueryCorpus.groupedBases(named, sameBinding, plan);
        }
        if (matching.isEmpty()) {
            // 找不到本发布支持指定投影的候选时，不能换用另一发布。
            throw QueryFailure.knowledge();
        }
        return matching;
    }

    /**
     * 分别解析并完整编译同版候选，日期或物理身份有歧义时在原轮次澄清。
     */
    private QueryCandidate compile(
            Scope scope,
            QueryProtocol.Plan plan,
            HistoricalFollowup followup,
            QueryProtocol.Memory memory,
            String question,
            Request row,
            QueryProtocol.Intent intent,
            QueryDates.DateSelection dates,
            QueryRequestedScope.ReferencedFilter referenced,
            String answeredDimension,
            String signature) {
        var compiler = new QuerySql();
        var terms = intent == null ? null : intent.conditions();
        // 直接复用上一轮的既定计划时，保留原来由用户确认的排除条件，不把它当成模型新提议。
        if (followup == null || plan != followup.previous()) {
            var goal = intent == null ? null : intent.goal();
            if (goal == null || goal.ranking() == null) {
                // 只有无结构化排行决定的旧回执才按原话做兼容补齐。
                plan = QueryRanking.align(plan, question, scope.bases());
            }
            if (plan == null
                    || goal != null && goal.ranking() != null && !QueryRanking.matches(plan, goal, scope.bases())) {
                if (goal != null && goal.answer() != null && !Boolean.TRUE.equals(intent.ambiguous())) {
                    throw QueryFailure.technical("QUERY_BINDING_CONFLICT");
                }
                // 不修改规划提出的方向、维度或组数。
                waitForAnswer(row, RANKING_CLARIFICATION);
                return null;
            }
            plan = QuerySql.normalize(plan, terms != null);
        }
        // 复用本次意图已核对的名单，比较结果仅在这一份候选编译期间有效。
        ValueComparison comparison = terms == null && referenced == null
                ? null
                : new QueryTextComparison(jdbc, () -> runAccess.requireRules(row, signature), intent);
        if (followup != null
                && (followup.previousWeek() || followup.adjacentDay() != null || followup.changesConfirmedDate())) {
            // 在匹配片段前固定原指标，模型给出的新计算字段不能影响候选范围。
            plan = compiler.withHistoricalMetric(plan, followup.previous());
        }
        if (followup == null
                && (intent == null
                        || intent.goal() == null
                        || intent.goal().answer() == null && !intent.goal().ranked())) {
            // 仅旧回执缺少完整意图时保留原来的名称恢复，新版不在编译前改换指标。
            plan = QueryMetricOutput.restoreFullName(question, plan, scope.bases());
        }
        plan = compiler.completeMetricFields(plan, scope.bases());
        var candidates = matchingBases(scope, plan);
        var day = businessDay(memory);
        var requestedDay = dates.day();
        QueryRequestedScope requested = null;
        var requiredDates = new ArrayList<LocalDate>();
        if (requestedDay != null) {
            // 日期移出普通条件前固定实际 SQL 必须包含的参数。
            requiredDates.add(requestedDay);
        }
        var exclusions = new ArrayList<QueryProtocol.CandidateExclusion>();
        if (terms != null) {
            // 按原计划的真实投影核对有哪些候选提供同一物理来源的字段映射。
            var projection = compiler.withTime(plan, List.of(), null);
            // 组合候选也要核实原话参数，否则分组列上的用户条件可能无法定位。
            var relevant = Stream.concat(
                            scope.bases().stream(), candidates.stream().filter(QueryCorpus.Basis::composed))
                    .filter(basis -> candidates.stream()
                            .anyMatch(anchor -> QueryCandidate.sameInputs(anchor, basis, projection)))
                    .toList();
            var month = "VALUES".equals(plan.operation()) ? null : dates.month();
            var businessTerms = new ArrayList<QueryProtocol.RequestedTerm>();
            for (var term : terms) {
                // 明细的业务月份可能是文本列，只有聚合的明确年月交给自然月绑定。
                if (QueryRequestedScope.repeatsScopeRole(relevant, plan, term, intent.goal(), row.question())) {
                    // 已由意图和同版映射共同核对的全体或分组声明不再充当业务值。
                    continue;
                }
                if (QueryDates.repeatsMonth(term, month)) {
                    requiredDates.add(month.atDay(1));
                    requiredDates.add(month.atEndOfMonth());
                } else if (!QueryRequestedScope.repeatsVerifiedDate(term, dates)) {
                    businessTerms.add(term);
                }
            }
            boolean editing = followup != null && followup.filterOnly();
            if (!editing
                    && businessTerms.stream()
                            .anyMatch(term -> "QUESTION".equals(term.source()) && "REMOVE".equals(term.action()))) {
                // 首问禁止借撤销动作删除条件。
                throw QueryFailure.knowledge();
            }
            requested = QueryRequestedScope.resolve(
                    relevant, plan, businessTerms, row.question(), row.supplement(), comparison, answeredDimension);
            if (editing && requested != null && !requested.validChange(followup.previous())) {
                // 撤销只能指向上轮确实存在的筛选，不能将空编辑视为成功。
                waitForAnswer(row, "请确认要修改的筛选字段和取值。");
                return null;
            }
            if (requested != null && intent.goal() != null && intent.goal().memberCount() != null) {
                // 只有意图声明的名单才允许无分组集合查询，模型自报的参数数量不能决定范围。
                requested = requested.withMembers(intent.goal().memberCount());
            }
            if (requested == null) {
                requestScope(row, intent);
                return null;
            }
        }
        if (referenced != null) {
            // 历史参数也参加发布筛选冲突和物理字段核对。
            requested = referenced.merge(requested);
            if (requested == null) {
                requestScope(row, intent);
                return null;
            }
        }
        if (requested != null) {
            // 用户原话所绑定的列由服务端负责。未覆盖的模型排除仍须拒绝。
            plan = QuerySql.normalize(requested.comparisonPlan(compiler, plan));
        }
        if (followup == null && (candidates.get(0).composed() || QuerySql.crossTableCount(plan))) {
            // 组合候选按同一用户范围核对，不能在删去条件后依靠语义复核重新授权。
            var confirmed = requested == null ? List.<QueryProtocol.Condition>of() : requested.conditions();
            for (var candidate : candidates) {
                // 固定条件同样来自已核准的指标修订，不需要用户再次给出。
                var constraints = new ArrayList<>(confirmed);
                constraints.addAll(compiler.provenFixedFilters(candidate, plan));
                if (candidate.composed() && requested == null
                        || QuerySql.needsGroupScope(candidate, plan, constraints, question)) {
                    // 无法将范围绑定到统计对象时，在原请求取得明确限定。
                    waitForAnswer(row, "请确认要统计哪些记录，以及需要包含或排除的条件。");
                    return null;
                }
            }
        }
        boolean hasHistory = !memory.recent().isEmpty() || !memory.earlier().isEmpty();
        boolean needsHistoricalInput = false;
        QueryFailure parameterFailure = null;
        QueryFailure unsupported = null;
        var gaps = new ArrayList<QueryFailure.Gap>();
        var complete = new ArrayList<QueryCandidate>();
        var anchors = new ArrayList<PlanAnchor>();
        for (var candidate : candidates) {
            // 每份同版候选独立核对时间、筛选、指标、关联和参数来源。
            try {
                var basis = candidate;
                if (followup != null) {
                    // 使用上一轮的关联修订编译，候选缺失原关联时继续寻找可沿用的片段。
                    basis = followup.usage().historicalBasis(candidate, followup.previous());
                    if (basis == null) {
                        addExclusion(requested, candidate, exclusions, "HISTORICAL_SCOPE_MISMATCH");
                        continue;
                    }
                }
                var basisPlan = plan;
                if (requested != null && !hasHistory) {
                    // 先分离公式内部子集，再核验普通筛选。显式用户条件由 requested 单独重新施加。
                    var scoped = compiler.separateSubset(basis, plan, question, intent.goal());
                    basisPlan = compiler.groundWithMonth(basis, scoped, question, dates.month(), intent.goal());
                }
                if (followup == null) {
                    // 排除不会进入实际查询的模型日期，再以真实物理输入比较其他发布。
                    var dated = compiler.dateInputs(basis, basisPlan, question, hasHistory, dates);
                    var inputs = requested == null ? compiler.independentBindingFilters(basis, dated, question) : dated;
                    if (QueryCandidate.sameInputs(basis, basis, inputs)) {
                        // 后备发布从同一输入独立解析自己确认的默认日期和固定规则。
                        anchors.add(new PlanAnchor(basis, inputs));
                    }
                }
                if (excluded(compiler, requested, basis, basisPlan, exclusions, comparison)) {
                    continue;
                }
                var resolved = followup == null
                        ? compiler.resolveTimeWithDates(basis, basisPlan, day, question, hasHistory, dates)
                        : resolveHistoricalFollowup(compiler, basis, basisPlan, followup, day, question, dates);
                if (resolved == null) {
                    // 只有原对象和关联已经核实，才把历史计划缺失归到日期澄清。
                    needsHistoricalInput |= followup != null;
                    addExclusion(
                            requested,
                            basis,
                            exclusions,
                            followup != null && followup.replacement() != null
                                    ? "FILTER_UNVERIFIABLE"
                                    : "DATE_UNVERIFIABLE");
                    continue;
                }
                // 语义复核、历史血缘与实际 SQL 使用同一份已合并指标条件的计划。
                resolved = compiler.applyMetricFilters(
                        basis, requested == null ? resolved : requested.apply(compiler, basis, resolved));
                var compiled = jdbc.compile(basis, resolved);
                if (!compiled.parameters().containsAll(requiredDates)) {
                    // 被移交的年月必须实际绑定月初和月末，不能把模型复述的日期静默丢弃。
                    addExclusion(requested, basis, exclusions, "USER_DATE_NOT_BOUND", resolved, compiled);
                    continue;
                }
                if (followup != null && !followup.usage().sameHistoricalScope(compiled.usage())) {
                    // 再次核对 SQL 实际使用的表和关联修订，保证日期追问仍在原执行范围内。
                    addExclusion(requested, basis, exclusions, "HISTORICAL_SCOPE_MISMATCH", resolved, compiled);
                    continue;
                }
                var verified = requested == null ? List.<QueryProtocol.Condition>of() : requested.conditions();
                if (followup != null && followup.filterOnly()) {
                    // 已独立核验的历史参数只在同一发布和执行血缘下复用，来源轮次记入许可。
                    verified = Stream.concat(verified.stream(), followup.previous().filters().stream())
                            .toList();
                }
                var parameterUse = compiler.checkWithHistory(
                        basis, resolved, question, memory, verified, dates.month(), dates.reference());
                complete.add(new QueryCandidate(resolved, basis, compiled, followup != null, parameterUse, null));
            } catch (QueryFailure failure) {
                if ("OUT_OF_SCOPE".equals(failure.state())) {
                    // 视图等不支持的对象不能作为完整依据，也不会遮挡可编译的普通表。
                    unsupported = failure;
                    addExclusion(requested, candidate, exclusions, failure.state());
                    continue;
                }
                if (!"KNOWLEDGE_INSUFFICIENT".equals(failure.state()) || failure.diagnostic() != null) {
                    // 权限、预算和技术错误保持原处理。
                    if (failure.gap() != null && candidates.size() > 1) {
                        // 提前终止的候选判断不能代表其余片段已核对。
                        throw QueryFailure.join(failure.joinAssessment());
                    }
                    throw failure;
                }
                if (failure.parameterMismatch() && parameterFailure == null) {
                    // 没有其他候选可以执行时，保留原有的一次参数修正入口。
                    parameterFailure = failure;
                }
                if (failure.gap() != null) {
                    // 只累计经过 Java 核对且具备确切标识的治理缺口。
                    gaps.add(failure.gap());
                }
                addExclusion(requested, candidate, exclusions, failure);
            }
        }
        if (complete.isEmpty()) {
            if (followup == null && parameterFailure == null && !anchors.isEmpty()) {
                // 模型选中的发布不适用时，只有原物理输入一致才允许使用其他召回口径。
                var anchor = anchors.get(0);
                if (anchors.stream()
                        .allMatch(item -> anchor.plan().equals(item.plan())
                                && QueryCandidate.sameInputs(anchor.basis(), item.basis(), anchor.plan()))) {
                    var alternatives = compileOtherBindings(
                            scope, anchor, dates, question, memory, requested, exclusions, comparison);
                    if (!alternatives.isEmpty()) {
                        // 多份等价证据可以复用，实际路径或结果口径不同则停止派发。
                        var fallback = alternatives.get(0);
                        if (alternatives.stream().anyMatch(other -> !fallback.sameOutcome(other, comparison))) {
                            if (requested != null) {
                                waitForAnswer(row, "有多个已发布的统计口径，你想查哪个范围？");
                                return null;
                            }
                            throw QueryFailure.knowledge();
                        }
                        return withSelection(fallback, requested, exclusions, scope, alternatives);
                    }
                }
            }
            // 无完整依据时保留不支持对象及原参数修正入口。
            if (unsupported != null) {
                throw unsupported;
            }
            if (followup != null && followup.replacement() != null && needsHistoricalInput) {
                // 映射缺失或重名时请用户明确要替换哪个范围。
                waitForAnswer(row, "你想替换前一轮的哪个筛选条件？请说明维度和取值。");
                return null;
            }
            if (followup != null
                    && parameterFailure == null
                    && needsHistoricalInput
                    && (followup.previousWeek() || followup.adjacentDay() != null || followup.changesConfirmedDate())) {
                // 原表仍可核实时，单独澄清尚不能确定的日期口径。
                waitForAnswer(row, followup.previousWeek() ? PREVIOUS_WEEK_CLARIFICATION : ADJACENT_DATE_CLARIFICATION);
                return null;
            }
            if (parameterFailure != null) {
                // 参数修正仍可继续处理这次原问。
                throw parameterFailure;
            }
            if (gaps.size() == candidates.size() && gaps.stream().allMatch(gaps.get(0)::equals)) {
                // 全部同版候选都证明缺少同一依据时，才把它作为反馈的定位依据。
                throw QueryFailure.knowledge(gaps.get(0));
            }
            throw QueryFailure.knowledge();
        }
        var selected = QueryTableSelection.select(
                complete.stream().map(QueryCandidate::compiled).toList(), scope.requiredObjects());
        if (selected.isEmpty()) {
            // 所有完整候选都参与比较，排序不能消解物理表歧义。
            waitForAnswer(row, TABLE_CLARIFICATION);
            return null;
        }
        var chosen = complete.get(selected.getAsInt());
        var viable = new ArrayList<QueryCandidate>();
        for (var candidate : complete) {
            // 同一发布的不同片段也可能是不同筛选或计量口径。
            if (candidate.compiled().usage().objects().stream()
                    .map(QueryUsage.ObjectRef::objectId)
                    .collect(Collectors.toSet())
                    .containsAll(scope.requiredObjects())) {
                viable.add(candidate);
            } else {
                addExclusion(
                        requested,
                        candidate.basis(),
                        exclusions,
                        "USER_TABLE_NOT_READ",
                        candidate.plan(),
                        candidate.compiled());
            }
        }
        if (viable.stream().anyMatch(other -> other != chosen && !chosen.sameOutcome(other, comparison))) {
            // 排名不能在同一发布内掩盖已编译口径的差异。
            waitForAnswer(row, "有多个已发布的统计口径，你想查哪个范围？");
            return null;
        }
        if (followup == null) {
            // 只要实际投影、筛选和日期引用同一批源字段，换一个中间表也属于潜在冲突。
            var anchor = anchors.stream()
                    .filter(item -> item.basis() == chosen.basis())
                    .findFirst()
                    .orElse(null);
            if (anchor != null) {
                // 同一模型输入不带入首选发布的固定值，防止漏判支付条件等冲突。
                var alternatives =
                        compileOtherBindings(scope, anchor, dates, question, memory, requested, exclusions, comparison);
                if (alternatives.stream().anyMatch(other -> !chosen.sameOutcome(other, comparison))) {
                    if (requested != null) {
                        waitForAnswer(row, "有多个已发布的统计口径，你想查哪个范围？");
                        return null;
                    }
                    throw QueryFailure.knowledge();
                }
                viable.addAll(alternatives);
            }
        }
        return withSelection(chosen, requested, exclusions, scope, viable);
    }

    /**
     * 独立编译本轮其他获准发布，保留原物理输入、指标名称、筛选和日期，不拼接证据。
     */
    private List<QueryCandidate> compileOtherBindings(
            Scope scope,
            PlanAnchor anchor,
            QueryDates.DateSelection dates,
            String question,
            QueryProtocol.Memory memory,
            QueryRequestedScope requested,
            List<QueryProtocol.CandidateExclusion> exclusions,
            ValueComparison comparison) {
        var plan = anchor.plan();
        var compiler = new QuerySql();
        var alternatives = new ArrayList<QueryCandidate>();
        var day = businessDay(memory);
        var requestedDay = dates.day();
        boolean hasHistory = !memory.recent().isEmpty() || !memory.earlier().isEmpty();
        var label = "VALUES".equals(plan.operation()) ? null : comparisonMetric(compiler, anchor);
        for (var basis : scope.bases()) {
            // 先以已确认的源字段身份排除同名异表，查询连接补入的表不参与输入身份比较。
            var binding = Ids.text(basis.binding().id());
            if (binding.equals(plan.binding())) {
                continue;
            }
            if (!QueryCandidate.sameInputs(anchor.basis(), basis, plan)) {
                // 不同物理输入未用于此轮查询。
                addExclusion(requested, basis, exclusions, "PHYSICAL_INPUT_MISMATCH");
                continue;
            }
            // 仅切换绑定。聚合维度、排序与行数上限必须与原计划一起重新编译。
            var sibling = new QueryProtocol.Plan(
                    plan.decision(),
                    plan.clarification(),
                    binding,
                    plan.operation(),
                    plan.metric(),
                    plan.unit(),
                    plan.fields(),
                    plan.filters(),
                    plan.time(),
                    plan.grouping());
            try {
                // 计算公式和源字段保持一致，后备指标需在原问题时间锚点上独立解析自己的业务日期。
                if (!"VALUES".equals(plan.operation())
                        && (label == null
                                || !label.equals(compiler.metric(basis, sibling).getLabel()))) {
                    addExclusion(requested, basis, exclusions, "METRIC_MISMATCH");
                    continue;
                }
                if (excluded(compiler, requested, basis, sibling, exclusions, comparison)) {
                    continue;
                }
                var timed = compiler.resolveTimeWithDates(basis, sibling, day, question, hasHistory, dates);
                var resolved = compiler.applyMetricFilters(
                        basis, requested == null ? timed : requested.apply(compiler, basis, timed));
                var other = jdbc.compile(basis, resolved);
                var objects = other.usage().objects().stream()
                        .map(QueryUsage.ObjectRef::objectId)
                        .collect(Collectors.toSet());
                if (!objects.containsAll(scope.requiredObjects())
                        || requestedDay != null && !other.parameters().contains(requestedDay)) {
                    // 明确指定的源表和业务日期必须真正进入 SQL。
                    var missing = !objects.containsAll(scope.requiredObjects())
                            ? "USER_TABLE_NOT_READ"
                            : "USER_DATE_NOT_BOUND";
                    addExclusion(requested, basis, exclusions, missing, resolved, other);
                    continue;
                }
                var parameterUse = compiler.checkWithHistory(
                        basis,
                        resolved,
                        question,
                        memory,
                        requested == null ? List.of() : requested.conditions(),
                        dates.month(),
                        dates.reference());
                alternatives.add(new QueryCandidate(resolved, basis, other, false, parameterUse, null));
            } catch (QueryFailure failure) {
                if ("OUT_OF_SCOPE".equals(failure.state())
                        || "KNOWLEDGE_INSUFFICIENT".equals(failure.state()) && failure.diagnostic() == null) {
                    // 证据不全或条件不适用的片段，不能制造实际关联冲突。
                    addExclusion(requested, basis, exclusions, failure);
                    continue;
                }
                // 后备发布提前失败时没有完成整轮取证，保留诊断但不自动关联。
                throw failure.gap() == null ? failure : QueryFailure.join(failure.joinAssessment());
            }
        }
        return alternatives;
    }

    /**
     * 回退固定已有确认的指标名称，公式由每个候选以自己的发布证据核对。
     */
    private String comparisonMetric(QuerySql compiler, PlanAnchor anchor) {
        var plan = anchor.plan();
        try {
            return compiler.metric(anchor.basis(), plan).getLabel();
        } catch (QueryFailure incomplete) {
            // 首选公式不可用时，仍能从其正式证据核对计划指定的指标名字。
            var named = plan.metric();
            boolean known = named != null
                    && !named.isBlank()
                    && anchor.basis().facts().values().stream()
                            .anyMatch(fact ->
                                    "METRIC".equals(fact.getTarget().getKind()) && named.equals(fact.getLabel()));
            return known ? named : null;
        }
    }

    /**
     * 在编译各发布前使用本轮相同的条件核对固定范围。
     */
    private boolean excluded(
            QuerySql compiler,
            QueryRequestedScope requested,
            Basis basis,
            QueryProtocol.Plan plan,
            List<QueryProtocol.CandidateExclusion> exclusions,
            ValueComparison comparison) {
        var reason = requested == null ? null : requested.exclusion(compiler, basis, plan, comparison);
        if (reason == null) {
            return false;
        }
        exclusions.add(reason);
        return true;
    }

    /**
     * 保留候选实际无法采用的有限原因，不向模型发异常或 SQL。
     */
    private void addExclusion(
            QueryRequestedScope requested,
            Basis basis,
            List<QueryProtocol.CandidateExclusion> exclusions,
            String reason) {
        addExclusion(requested, basis, exclusions, reason, null, null);
    }

    /**
     * 两条选路共用实际编译失败证据，公开状态继续使用统一错误协议。
     */
    private void addExclusion(
            QueryRequestedScope requested,
            Basis basis,
            List<QueryProtocol.CandidateExclusion> exclusions,
            QueryFailure failure) {
        var assessment = failure.joinAssessment();
        if (requested != null && assessment != null) {
            // 关联未编译成功，记录已核验的键和判断日期供独立复查。
            exclusions.add(new QueryProtocol.CandidateExclusion(
                    Ids.text(basis.binding().id()),
                    basis.ordinal(),
                    assessment.reason(),
                    List.of(),
                    QueryRequestedScope.candidateEvidence(basis, null, null, assessment),
                    null));
        } else {
            // 没有可核对的关联轨迹时保留原本的排除理由。
            addExclusion(requested, basis, exclusions, failure.state());
        }
    }

    /**
     * 对已编译候选附上可实际核对的日期、筛选和读取范围。
     */
    private void addExclusion(
            QueryRequestedScope requested,
            Basis basis,
            List<QueryProtocol.CandidateExclusion> exclusions,
            String reason,
            QueryProtocol.Plan plan,
            QuerySql.Compiled compiled) {
        if (requested != null) {
            // 旧回执继续使用已有独立复核输入形状。
            exclusions.add(QueryRequestedScope.excluded(basis, reason, List.of(), plan, compiled));
        }
    }

    /**
     * 交付给独立语义节点的实际范围和排除理由保持和选路一致。
     */
    private QueryCandidate withSelection(
            QueryCandidate chosen,
            QueryRequestedScope requested,
            List<QueryProtocol.CandidateExclusion> exclusions,
            Scope scope,
            List<QueryCandidate> viable) {
        if (requested == null) {
            return chosen;
        }
        for (var candidate : scope.bases()) {
            // 同一已核验范围内的每段未选片段都有身份、理由及证据。
            if (sameFragment(chosen.basis(), candidate)
                    || exclusions.stream()
                            .anyMatch(reason -> reason.binding()
                                            .equals(Ids.text(candidate.binding().id()))
                                    && reason.ordinal() == candidate.ordinal())) {
                continue;
            }
            var equivalent = viable.stream()
                    .filter(item -> sameFragment(item.basis(), candidate))
                    .findFirst();
            if (equivalent.isPresent()) {
                var item = equivalent.orElseThrow();
                addExclusion(requested, candidate, exclusions, "EQUIVALENT_PLAN", item.plan(), item.compiled());
            } else {
                // 匹配阶段或已沿用的历史范围可能已限制此候选的实际输入。
                addExclusion(
                        requested,
                        candidate,
                        exclusions,
                        chosen.usesHistoricalScope() ? "HISTORICAL_SCOPE_MISMATCH" : "PLAN_INPUT_NOT_COMPARABLE");
            }
        }
        var review = new QueryProtocol.SelectionReview(
                requested.terms(),
                requested.conditions(),
                List.copyOf(exclusions),
                QueryRequestedScope.candidateEvidence(chosen.basis(), chosen.plan(), chosen.compiled()));
        return new QueryCandidate(
                chosen.plan(),
                chosen.basis(),
                chosen.compiled(),
                chosen.usesHistoricalScope(),
                chosen.parameterUse(),
                review);
    }

    /**
     * 发布与片段序号共同识别同一候选。
     */
    private boolean sameFragment(Basis first, Basis second) {
        return first.binding().id() == second.binding().id()
                && (first.ordinal() == second.ordinal()
                        || first.composed() && Objects.equals(first.dimensionOrdinal(), second.ordinal()));
    }

    /**
     * 只把用户改变的时间或维度合并到上一轮实际执行的计划。
     */
    private QueryProtocol.Plan resolveHistoricalFollowup(
            QuerySql compiler,
            QueryCorpus.Basis basis,
            QueryProtocol.Plan plan,
            HistoricalFollowup followup,
            LocalDate day,
            String question,
            QueryDates.DateSelection dates) {
        var previous = followup.previous();
        if (followup.filterOnly()) {
            // 原范围完整保留，只有已定位的编辑能在 requested.apply 中改变它。
            return previous;
        }
        var requestedDay = dates.day();
        if (followup.replacement() != null) {
            // 只应用唯一确认的值映射，直接保留上轮完整时间计划。
            return QueryRequestedScope.replacePreviousValue(compiler, basis, previous, followup.replacement());
        }
        if (followup.month() != null) {
            // 已核验时间列继续承接自然月，保留同一发布及其他业务约束。
            var prior = previous.time();
            if (prior == null || !QueryCorpus.isDateField(basis, prior.field())) {
                return null;
            }
            var month = followup.month();
            var window = new QueryProtocol.TimeSelection(
                    prior.field(),
                    "RANGE",
                    month.atDay(1).toString(),
                    month.atEndOfMonth().toString(),
                    false);
            return compiler.historicalConditions(basis, previous, previous, question, window);
        }
        if (followup.previousWeek()) {
            // 上周使用本轮接受日所在的自然周，其他条件仍来自原轮次。
            var shifted = dates.reference() != null
                    ? compiler.bindWeek(basis, previous, dates.reference().start())
                    : compiler.followPreviousWeek(basis, previous, day);
            return shifted == null
                    ? null
                    : compiler.historicalConditions(basis, shifted, previous, question, shifted.time());
        }
        if (followup.changesConfirmedDate()) {
            // 模型只提供新条件候选，Java 复核要替换的日期列。
            var proposed = followup.adjacentDay() == null && requestedDay == null
                    ? compiler.resolveTimeWithDates(basis, plan, day, question, true, dates)
                    : plan;
            var changed = compiler.changedHistoricalDate(
                    basis, previous, proposed, question, followup.adjacentDay(), requestedDay);
            return changed == null ? null : compiler.historicalConditions(basis, proposed, previous, question, changed);
        }
        if (followup.adjacentDay() != null) {
            // 沿用原业务日偏移，不让当前草案改变其他筛选。
            var shifted = compiler.followBusinessDay(basis, plan, previous, followup.adjacentDay());
            return shifted == null
                    ? null
                    : compiler.historicalConditions(basis, shifted, previous, question, shifted.time());
        }
        return compiler.historicalConditions(
                basis,
                plan,
                previous,
                question,
                null,
                dates.reference() == null ? null : dates.reference().kind() == QueryHistory.Kind.KEEP_SCOPE);
    }

    /**
     * 本轮可沿用的历史计划及用户要求的日期或筛选变更。
     *
     * @param previous 上一轮已验证的实际计划
     * @param adjacentDay 用户要求的相邻日偏移
     * @param previousWeek 是否按上一个自然周逐日查询
     * @param changesConfirmedDate 是否明确修改日期并仍需沿用原执行范围
     * @param month 本轮明确替换的自然月
     * @param replacement 本轮明确替换的维度取值
     * @param usage 上一轮实际使用的物理对象及筛选列
     */
    private record HistoricalFollowup(
            QueryProtocol.Plan previous,
            Integer adjacentDay,
            boolean previousWeek,
            boolean changesConfirmedDate,
            YearMonth month,
            String replacement,
            QueryUsage usage,
            boolean filterOnly) {}

    /**
     * 澄清和任务恢复都沿用请求接收时的北京时间日期。
     */
    private LocalDate businessDay(QueryProtocol.Memory memory) {
        return Instant.parse(memory.timeAnchor())
                .atZone(ZoneId.of("Asia/Shanghai"))
                .toLocalDate();
    }

    /**
     * 模型所选发布中已解析日期和筛选的计划，作为其他发布的物理输入边界。
     */
    private record PlanAnchor(Basis basis, QueryProtocol.Plan plan) {}

    /**
     * 定期检查实际在途执行的当前资格并尝试取消，独立于查询工作线程。
     */
    @Scheduled(fixedDelay = 1000)
    void observe() {
        leases.forEach((id, run) -> requests.renew(id, run));
        running.forEach((execution, run) -> {
            // 逐条核验在途查询的实时权限。
            try {
                // 任何不再允许的执行交给 JDBC 取消。
                runAccess.verifyRunning(run.row(), run.binding(), run.signature());
            } catch (BizIllegalException | QueryFailure cannotContinue) {
                // 未能继续核验时对该轮尝试停止源查询。
                jdbc.cancel(execution);
            }
        });
    }

    /**
     * 修复遗留待核实状态与过期结果，不自动重发已派发的 SQL。
     */
    @Scheduled(fixedDelay = 15000)
    void expire() {
        requests.expire();
        requests.expireResults();
        explanations.expire();
    }

    /**
     * 首次解析固定模型修订与对话证据，随后只复用该快照。
     */
    private RunInput prepare(Request row, String signature, boolean noRules) {
        if (row.runInput() != null) {
            // 恢复使用已固化输入，不重新选择目录、上下文和模型。
            var saved = json.read(row.runInput(), RunInput.class);
            if (!signature.equals(saved.signature())) {
                // 旧冻结规则与当前规则不一致时停止恢复。
                throw QueryFailure.denied();
            }
            return saved;
        }
        return runAccess.asActor(row, () -> {
            // 首次派发只在原主体授权下固定依赖与证据。
            runAccess.requireRules(row, signature);
            var bindings = corpus.bindings(row.sourceId());
            if (bindings.isEmpty()) {
                // 没有生效知识时确立来源级缺口，不调用模型猜测原因。
                throw QueryFailure.noPublishedKnowledge();
            }
            var memory = memory(row, signature);
            var frozen = new RunInput(
                    signature,
                    memory,
                    bindings,
                    models.revision("sql-generate"),
                    models.revision("sql-semantic-check"),
                    noRules ? null : models.revision("output-meaning"),
                    models.repairRevision(),
                    models.revision("intent"),
                    memory.earlier().isEmpty() ? 0L : models.historySummaryRevision(),
                    null,
                    models.rerankRevision(),
                    null,
                    null,
                    true,
                    true,
                    List.of(),
                    models.workflowVersion());
            if (requests.freeze(row.id(), row.runVersion(), json.write(frozen)) != 1) {
                // 只有当前代次可写首次冻结的上下文。
                throw QueryFailure.technical();
            }
            return frozen;
        });
    }

    /**
     * 摘要先落盘再进入理解和规划，恢复及补充沿用同一份上下文。
     */
    private PreparedHistory history(Request row, String signature, RunInput frozen, QueryModels.Run run) {
        var memory = frozen.memory();
        var revision = frozen.historySummaryRevision();
        if (revision == null || memory.earlier().isEmpty()) {
            // 旧版冻结轮次及无早期历史的轮次沿用原输入。
            return new PreparedHistory(memory, null);
        }
        SummaryDecision decision = frozen.historySummary();
        if (decision == null) {
            // 同一原输入确定性消除已纠正的旧条件，缺少模型时仍有可用摘要。
            var input = QueryHistorySummary.input(memory);
            decision = QueryHistorySummary.decide(input, null);
            if (revision != 0L && !input.earlier().isEmpty()) {
                decision = selectHistory(row, signature, run, revision, input, decision);
            }
        }
        return new PreparedHistory(QueryHistorySummary.apply(memory, decision), decision.applied() ? revision : null);
    }

    /**
     * 调用已获准的可选摘要节点，并固定成功或回退结果。
     */
    private SummaryDecision selectHistory(
            Request row,
            String signature,
            QueryModels.Run run,
            long revision,
            QueryProtocol.Memory input,
            SummaryDecision fallback) {
        evidenceRetrieval.verifyHistory(row, signature, input);
        var selected = fallback;
        try {
            // 用户补充不改变已登记的摘要输入，仍使用原问题。
            selected = QueryHistorySummary.decide(
                    input, models.summarize(run, revision, QueryModels.MODEL_TIMEOUT_SECONDS, row.question(), input));
        } catch (QueryFailure | BizIllegalException unavailable) {
            if (unavailable instanceof QueryFailure failure && "RECOVERY_PENDING".equals(failure.state())) {
                // 原摘要仍可能完成，先核实同一回执。
                throw failure;
            }
            // 无法恢复的可选摘要回退到结构化口径。
            log.info("问数历史摘要回退，request={}", row.id());
        }
        // 摘要期间的取消、撤权或知识变化优先于回退和后续派发。
        evidenceRetrieval.verifyHistory(row, signature, input);
        if (requests.freezeSummary(row.id(), row.runVersion(), json.write(selected)) != 1) {
            // 失去租约后禁止当前工作者使用尚未固定的输入。
            throw QueryFailure.technical();
        }
        return selected;
    }

    /**
     * 长对话的发布依赖在后续使用摘要前仍须保持可用。
     */
    private void verifyEarlier(Request row, String signature, QueryProtocol.Memory memory) {
        if (!memory.earlier().isEmpty()) {
            // 短对话继续沿用现有的检索与权限核对路径。
            evidenceRetrieval.verifyHistory(row, signature, memory);
        }
    }

    /**
     * 本轮供后续节点使用的上下文和实际采用的摘要模型修订。
     */
    private record PreparedHistory(QueryProtocol.Memory memory, Long modelRevision) {}

    /**
     * 复验沿用原问题接受日，追问另核复验人自己的同源前文，使用当前发布与当前权限。
     */
    private QueryProtocol.Memory memory(Request row, String signature) {
        if (row.recheckOriginId() == null) {
            // 普通问数可核对同一对话中的确切前文。
            return context.capture(row, signature);
        }
        var original = requests.get(row.recheckOriginId());
        if (row.inheritContext()) {
            // 受理至实际派发之间可能撤权或过期，重新取得复验人自己的同会话输入。
            var previous = row.previousId() == null ? null : requests.get(row.previousId());
            if (previous == null
                    || previous.userId() != row.userId()
                    || previous.sourceId() != row.sourceId()
                    || !Objects.equals(previous.conversationId(), row.conversationId())) {
                // 拒绝串用其他账号或会话。
                throw QueryFailure.denied();
            }
            var rebuilt = context.rebuild(original, previous, signature);
            if (rebuilt == null) {
                // 不能安全重建时绝不以裸追问降级执行。
                throw QueryFailure.knowledge();
            }
            return rebuilt;
        }
        return new QueryProtocol.Memory(
                original.createdAt().toInstant(ZoneOffset.UTC).toString(), List.of(), List.of());
    }

    /**
     * 已捕获结果可被新调度进程交付，交付前核对当前权限和原快照内容。
     */
    private void finish(Request row) {
        tx.executeWithoutResult(status -> {
            // 交付和解释登记都基于同一受保护的已捕获结果。
            guard.lockShared();
            var captured = requests.get(row.id());
            if (captured.runVersion() != row.runVersion() || !"FINALIZING".equals(captured.state())) {
                // 禁止用旧租约交付其他代次或尚未捕获的结果。
                throw QueryFailure.technical();
            }
            if (captured.result() == null) {
                // 超过结果保留期的已捕获轮次不能继续交付。
                throw QueryFailure.technical("QUERY_RESULT_EXPIRED");
            }
            var settings = json.read(captured.reasoning(), Reasoning.class);
            var rules = runAccess.verifyBinding(
                    row, captured.bindingId(), captured.ruleSignature(), settings.configuration());
            if (!rules.isEmpty()) {
                // 回收旧队列时也须使用当前已核验的限制检查原结果。
                output.checkResult(rules, json.read(captured.result(), QueryDataVO.class), json);
            }
            if (requests.deliver(row.id(), row.runVersion()) != 1) {
                // 原状态仍由台账决定，取消意图和租约竞争不会在这里冒充取消成功。
                throw QueryFailure.technical();
            }
            // 首次说明读取同一事务内的交付记录及独立额度。
            explanations.initial(requests.get(row.id()));
        });
    }

    /**
     * 更新可订阅进度，已经取消的轮次无后续生成。
     */
    private void updateStage(Request row, String stage) {
        if (requests.stage(row.id(), row.runVersion(), stage) != 1) {
            // 无法推进当前轮次时停止后续外发。
            throw new QueryFailure("USER_CANCELLED");
        }
    }

    /**
     * 只在确实已登记执行时保留运行、实际成功或未知记录。
     */
    private void stop(Request row, String state, String execution, String reason, String signature, String gapKey) {
        stop(row, state, execution, reason, signature, gapKey, null);
    }

    /**
     * 已确认的节点失败使用实际失败阶段，取消仍以权威请求为准。
     */
    private void stop(
            Request row, String state, String execution, String reason, String signature, String gapKey, String phase) {
        var latest = requests.get(row.id());
        String actual = latest.executionId() == null
                ? "NOT_SUBMITTED"
                : "SUCCEEDED".equals(latest.executionState()) || "SUCCEEDED".equals(execution)
                        ? "SUCCEEDED"
                        : "UNKNOWN";
        String diagnostic =
                switch (state) {
                    case "KNOWLEDGE_INSUFFICIENT" -> reason == null ? "INSUFFICIENT_KNOWLEDGE" : reason;
                    case "TECHNICAL_FAILURE" -> reason == null ? "QUERY_RUNTIME_FAILURE" : reason;
                    default -> null;
                };
        if (phase == null) {
            // 源执行及普通业务判断使用所在的台账阶段。
            requests.stop(row.id(), row.runVersion(), state, actual, diagnostic, signature, gapKey);
        } else {
            // 原模型节点可能处于当前轮次已经走过的阶段。
            requests.stopAtPhase(row.id(), row.runVersion(), state, actual, diagnostic, signature, gapKey, phase);
        }
    }

    /**
     * 核验完成的计划以及须与执行许可同事务留下的证据。
     */
    private record PreparedPlan(
            QueryCorpus.Basis basis,
            QuerySql.Compiled compiled,
            Reasoning reasoning,
            QueryUsage usage,
            QueryProtocol.MemoryTurn referencedTurn) {}

    /**
     * 独立心跳复核在途许可所用的请求、发布与输出签名。
     */
    private record Running(Request row, long binding, String signature) {}
}
