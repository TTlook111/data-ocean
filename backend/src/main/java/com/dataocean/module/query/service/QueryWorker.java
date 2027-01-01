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
import com.dataocean.module.query.entity.vo.QueryColumnVO;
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
import com.dataocean.module.query.service.QueryTableSelection.Scope;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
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
            if (!row.validation()) {
                // 普通问数在读取任何额外知识前执行原问检查。
                models.checkRequest(row.id(), question, output.requestPolicies(rules));
            }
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
        // 只解析已支持的规则协议，稳定编号不进入模型输入。
        var fieldRules = rules.stream()
                .map(rule -> OutputRuleSupport.protectedColumn(rule.getContent()))
                .filter(Objects::nonNull)
                .map(Long::valueOf)
                .toList();
        boolean onlyFieldRules = fieldRules.size() == rules.size();
        var frozen = prepare(row, signature, onlyFieldRules);
        if (row.validation()) {
            // 验收要先固定候选和模型身份，再做同一个纯计算预检。拒答不进入模型或 JDBC。
            models.checkRequest(row.id(), question, output.requestPolicies(rules));
        }
        var round = frozen.clarifications().size();
        var run = new QueryModels.Run(
                row.id(),
                row.runVersion(),
                round == 0 && row.clarificationCommand() != null ? 1 : round,
                frozen.workflowVersion());
        var flow = new QueryDispatch(models, run);
        // 授权记忆只能裁剪。话题、日期和目标表由同一次 Python 回执确定。
        var input = new QueryModels.FrameInput(row.question(), row.supplement(), row.clarification(), frozen.memory());
        var frame = models.frame(run, input);
        frame.calendar().verify(businessDay(frozen.memory()));
        if (frame.action() == Action.UNSUPPORTED_TIME_WINDOWS) {
            // Python 已报告当前协议无法表达完整时间意图，禁止申请后续工具。
            throw QueryFailure.unsupportedDefinition(frame.action().name());
        }
        if (frame.calendar().restated()
                && row.previousId() != null
                && frozen.standaloneRound() == null
                && requests.freezeDecision(row.id(), row.runVersion(), "$.standaloneRound", json.write(round)) != 1) {
            // 仅将本次确切的独立答复凭据交给反馈复验，后续追加会改变序号。
            throw QueryFailure.technical();
        }
        if (frame.action() == Action.WAIT) {
            waitForAnswer(row, output.readableClarification(rules, frame.clarification()));
            return null;
        }
        var sourceMemory = frozen.memory();
        var first = frame.first();
        if (first != null) {
            if (first < 0 || first > sourceMemory.recent().size()) {
                throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
            }
            sourceMemory = new QueryProtocol.Memory(
                    sourceMemory.timeAnchor(),
                    sourceMemory.recent().subList(first, sourceMemory.recent().size()),
                    List.of());
        }
        var recent = sourceMemory.recent();
        var latest = recent.isEmpty() ? null : recent.get(recent.size() - 1);
        frame.history().verify(latest == null ? null : latest.requestId(), frame.calendar());
        if (frame.action() != Action.UNDERSTAND && frame.action() != Action.RECALL) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        boolean fixedDate = frame.action() == Action.RECALL;
        Long outputRevision = frozen.outputRevision();
        var opening = flow.active()
                ? flow.next(
                        Stage.OPEN,
                        Set.of(Action.SUMMARY, Action.UNDERSTAND, Action.RECALL),
                        sourceMemory.earlier().isEmpty() ? null : "EARLIER",
                        fixedDate ? "FIXED" : null)
                : Action.SUMMARY;
        var history = opening == Action.SUMMARY && first == null
                ? history(row, signature, frozen, run, frame.earlier())
                : new PreparedHistory(sourceMemory, null);
        var memory = history.memory();
        if (flow.active() && opening == Action.SUMMARY) {
            opening = flow.next(Stage.HISTORY, Set.of(Action.UNDERSTAND, Action.RECALL), fixedDate ? "FIXED" : null);
        }
        if (flow.active() && opening != frame.action()) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        var retrieval = evidenceRetrieval.retrieveBasis(
                row, signature, question, frozen, run, memory, fixedDate, frame.calendar(), frame.history());
        var retrievalIntent = retrieval.intent();
        // 引用只能指向本次获准的同会话轮次，编译和派发锁内仍按原执行血缘复验。
        var link = retrievalIntent == null || retrievalIntent.goal() == null
                ? null
                : retrievalIntent.goal().link();
        var prior = link == null ? latest : memory.requireRecent(link.requestId());
        var evidenceOrder = retrieval;
        if (prior != null
                && (link != null
                        || frame.history().continuation()
                        || retrievalIntent != null && retrievalIntent.scopeReference() != null)) {
            // 血缘来自本人的原始执行，模型不能添加其他轮次。
            var retained = runAccess.asActor(row, () -> {
                runAccess.requireRules(row, signature);
                var usage = context.executionUsage(row, signature, prior);
                if (usage == null) {
                    // 无依据时不得提供旧章节；若明确引用历史，执行前仍会拒绝。
                    return retrieval.bases();
                }
                return corpus.retainHistory(row.sourceId(), frozen.bindings(), retrieval.bases(), usage);
            });
            evidenceOrder =
                    new QueryEvidenceRetrieval.RetrievedBasis(retained, retrieval.modelRevision(), retrievalIntent);
        }
        if (!fieldRules.isEmpty()) {
            // 先核对明确要求披露的字段，避免规划、绑定或编译提前结束时遗漏权限拒绝。
            var candidates = evidenceOrder.bases();
            var columns = runAccess.asActor(row, () -> {
                // 原发起人的当前规则必须仍与本轮冻结签名相符。
                runAccess.requireRules(row, signature);
                return corpus.outputColumns(row.sourceId(), candidates, Set.copyOf(fieldRules));
            });
            if (retrievalIntent != null && retrievalIntent.changes() != null) {
                // 仅传递待核实的正式目标，不在平台解释含义。
                models.checkRequest(row.id(), question, List.of(), columns, retrievalIntent);
            } else {
                models.checkRequest(row.id(), question, List.of(), columns);
            }
        }
        var scope = evidenceRetrieval.planningScope(row, signature, frozen, memory, evidenceOrder, frame.targets());
        var bases = scope.bases();
        if (bases.isEmpty() && retrievalIntent != null && Boolean.TRUE.equals(retrievalIntent.ambiguous())) {
            waitForAnswer(row, output.readableClarification(rules, retrievalIntent.prompt()));
            return null;
        }
        if (bases.isEmpty()) {
            throw QueryFailure.evidence(false);
        }
        updateStage(row, "GENERATING");
        var evidence = bases.stream()
                .map(basis -> Basis.evidenceSnippet(basis, frozen.workflowVersion()))
                .toList();
        var payload = new QueryModels.FrameInput(row.question(), row.supplement(), row.clarification(), memory);
        boolean unified = QueryProtocol.unified(run.workflowVersion());
        // 新请求只有语义引擎入口，旧协议仅按受理时冻结的版本恢复。
        QueryProtocol.Intent intent;
        QueryModels.Resolution initial;
        if (unified) {
            var answer =
                    models.engine(run, frozen.intentRevision(), frame, payload, bases, evidence, retrievalIntent, null);
            intent = answer.intent();
            initial = answer.resolution();
            if (initial.action() == QueryModels.Next.PLAN) {
                throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
            }
            if (initial.action() == QueryModels.Next.WAIT) {
                waitForAnswer(row, output.readableClarification(rules, initial.prompt()));
                return null;
            }
            if (initial.action() == QueryModels.Next.GAP) {
                throw QueryFailure.evidence(true);
            }
            if (initial.plan() != null && "KNOWLEDGE".equals(initial.plan().decision())) {
                deliverKnowledge(row, run, frozen, question, bases, initial.plan(), memory, intent);
                return null;
            }
            if (!fieldRules.isEmpty()) {
                // 检索后再次核实模型定位的输出用途，不能经概念补全扩大可见范围。
                var columns = runAccess.asActor(
                        row, () -> corpus.outputColumns(row.sourceId(), bases, Set.copyOf(fieldRules)));
                models.checkRequest(row.id(), question, List.of(), columns, intent);
            }
        } else {
            intent = retrievalIntent;
            initial = models.resolve(run, "route", frame, payload, bases, evidence, intent, null);
        }
        if (initial.action() == QueryModels.Next.UNSUPPORTED_TIME_WINDOWS) {
            // 旧回执在 Python 完整性核对中被阻止，不申请规划或复用工具。
            throw QueryFailure.unsupportedDefinition(initial.action().name());
        }
        boolean generated = !unified && initial.action() == QueryModels.Next.PLAN;
        if (flow.active()) {
            // 仅按结构化回执来源调度，业务选择由 Python 完成。
            boolean expanded = intent != null && intent.changes() != null && initial.action() == QueryModels.Next.READY;
            var next = flow.next(
                    Stage.EVIDENCE,
                    expanded ? Set.of(Action.EXPAND) : Set.of(Action.PLAN, Action.REUSE, Action.WAIT),
                    initial.action() == QueryModels.Next.WAIT ? "AMBIGUOUS" : null,
                    expanded ? "EXPANDED" : initial.action() == QueryModels.Next.READY ? "INHERIT" : null);
            if (generated != (next == Action.PLAN) && initial.action() != QueryModels.Next.GAP) {
                throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
            }
        }
        var scopeIntent = intent == null || intent.conditions() == null ? null : intent;
        long generation = frozen.generationRevision();
        Long usedRepair = null;
        var resolved = initial;
        if (generated) {
            // 只有实际需要提案模型时才对缺失分配报错，不得偷偷换模型。
            if (generation == 0L) {
                throw QueryFailure.modelUnavailable();
            }
            verifyEarlier(row, signature, memory);
            var proposed = models.plan(
                    run, generation, QueryModels.MODEL_TIMEOUT_SECONDS, question, evidence, rules, memory, scopeIntent);
            if (proposed == null || proposed.decision() == null) {
                throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
            }
            if ("KNOWLEDGE".equals(proposed.decision())) {
                deliverKnowledge(row, run, frozen, question, bases, proposed, memory, scopeIntent);
                return null;
            }
            if (!ready(row, rules, proposed)) {
                return null;
            }
            runAccess.requireRules(row, signature);
            resolved = models.resolve(run, "bind", frame, payload, bases, evidence, intent, proposed);
        }
        var changes = intent == null ? null : intent.changes();
        requireOrigin(resolved.plan(), changes, generated);
        boolean includeActual = unified || Integer.valueOf(6).equals(frozen.workflowVersion());
        QueryCandidate checked;
        try {
            checked = compile(scope, resolved, prior, row, signature, intent, rules, includeActual);
        } catch (QueryFailure invalid) {
            if (!generated || !invalid.parameterMismatch()) {
                throw invalid;
            }
            // 只有明确的物理类型错误可以在原权限和预算内申请一次参数修正。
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
                throw QueryFailure.modelUnavailable();
            }
            evidenceRetrieval.verifyHistory(row, signature, memory);
            var revised = models.repairParameter(
                    run,
                    repair,
                    QueryModels.MODEL_TIMEOUT_SECONDS,
                    question,
                    evidence,
                    rules,
                    resolved.plan(),
                    memory,
                    scopeIntent);
            if (!ready(row, rules, revised)) {
                return null;
            }
            usedRepair = repair;
            runAccess.requireRules(row, signature);
            resolved = models.resolve(run, "rebind", frame, payload, bases, evidence, intent, revised);
            // 修复只能替换原有普通提案，不得引入新的执行模板。
            requireOrigin(resolved.plan(), changes, true);
            checked = compile(scope, resolved, prior, row, signature, intent, rules, includeActual);
        }
        if (checked == null) {
            return null;
        }
        if (resolved.lookup() != null) {
            // 先核对正式查询的字段与授权，再开放同列、同原词的一次有限成员取证。
            var lookup = resolved.lookup();
            var term = lookup.condition();
            var approved = checked.basis();
            lookup.requireRequest(onlyFieldRules, generated, intent, resolved);
            output.checkProjection(rules, approved, checked.compiled().projection());
            output.checkProjection(rules, approved, List.of(term.field()));
            output.checkDisclosure(
                    rules, approved.binding().title(), checked.compiled().scope());
            verifyEarlier(row, signature, memory);
            var config = approved.source().configurationId();
            var bindingId = approved.binding().id();
            Runnable verify = () -> runAccess.verifyBinding(row, bindingId, signature, config);
            verify.run();
            log.info("成员取证开始，request={}，binding={}，候选数量={}", row.id(), bindingId, lookup.exact() ? 1 : 2);
            var presence = jdbc.presence(approved, lookup, verify);
            log.info("成员取证完成，request={}，binding={}", row.id(), bindingId);
            var confirmed = unified
                    ? models.engine(run, frozen.intentRevision(), frame, payload, bases, evidence, intent, presence)
                            .resolution()
                    : models.resolve(run, "verify-member", frame, payload, bases, evidence, intent, null, presence);
            lookup.requireReply(resolved, confirmed, presence);
            checked = compile(scope, confirmed, prior, row, signature, intent, rules, includeActual);
            if (checked == null) {
                return null;
            }
        }
        var plan = checked.plan();
        var basis = checked.basis();
        var compiled = checked.compiled();
        var answer =
                intent == null || intent.goal() == null ? null : intent.goal().answer();
        boolean mixed = answer != null && answer.mode() == QueryProtocol.AnswerMode.MIXED;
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
        var chosenEvidence = Basis.evidenceSnippet(basis, frozen.workflowVersion());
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
        var parameterBases = new ArrayList<QueryCorpus.Basis>();
        if (checked.parameterUse().published()) {
            // 编译时以正式片段核验了实际使用的参数。
            parameterBases.add(basis);
        }
        var usage = compiled.usage().withBasis(basis, parameterBases, contextIds);
        return new PreparedPlan(basis, compiled, reasoning, usage, resolved.previousId() == null ? null : prior);
    }

    /** 只有受理时冻结的变更能授权特殊执行协议。旧提案及参数修复都不可插入计算分支。 */
    static void requireOrigin(QueryProtocol.Plan plan, QueryProtocol.Changes changes, boolean generated) {
        if (plan == null) {
            return;
        }
        var op = plan.operation();
        boolean state = "STATE_END".equals(op) || "STATE_AVG".equals(op);
        boolean graph = plan.program() != null;
        boolean field = op != null && QuerySql.FIELD_OPERATIONS.containsKey(op);
        if (!graph && !state && !field && plan.operands() == null) {
            return;
        }
        if (generated
                || changes == null
                || graph && !plan.program().equals(changes.program())
                || state && !op.equals(changes.output())) {
            throw QueryFailure.planTargetMismatch();
        }
    }

    /**
     * 只处理状态及受控诊断，未获可执行结果时禁止创建源端许可。
     */
    private boolean ready(Request row, List<OutputRuleVO> rules, QueryProtocol.Plan proposed) {
        switch (proposed.decision()) {
            case "READY" -> {
                return true;
            }
            case "CLARIFY" -> {
                // 缺少改变业务结果的条件时，暂停在原轮次。
                waitForAnswer(row, output.readableClarification(rules, proposed.clarification()));
                return false;
            }
            case "DENIED" -> throw QueryFailure.denied();
            case "UNSUPPORTED_PRODUCT",
                    "UNSUPPORTED_AVERAGE",
                    "UNSUPPORTED_TENTHS",
                    "UNSUPPORTED_PERCENT",
                    "UNSUPPORTED_DIVISION",
                    "UNSUPPORTED_PARALLEL",
                    "MISSING_SHARE_EXCLUSION",
                    "MISSING_SHARE_UNION",
                    "MISSING_SHARE_BASE",
                    "MISSING_ROW_GRAIN",
                    "MISSING_WEIGHT_BASIS",
                    "MISSING_UNIT_SCALE",
                    "MISSING_SUM_GRAIN" -> {
                // 需求本身已明确，当前发布无法表达。不能再让用户重复回答，也不能进入 JDBC。
                throw QueryFailure.unsupportedDefinition(proposed.decision());
            }
            case "NO_KNOWLEDGE" -> {
                throw QueryFailure.evidence(true);
            }
            case "OUT_OF_SCOPE" -> throw new QueryFailure("OUT_OF_SCOPE");
            default -> throw QueryFailure.technical();
        }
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
                || plan.factor() != null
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
        var snippet = Basis.evidenceSnippet(basis, frozen.workflowVersion());
        var review = new QueryModels.Review(question, List.of(snippet), rules, plan, memory);
        var revisions = new ArrayList<String>();
        revisions.add(Ids.text(
                QueryProtocol.unified(run.workflowVersion()) ? frozen.intentRevision() : frozen.generationRevision()));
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
                                var expected = prepared.reasoning().plan().unit();
                                if (expected != null
                                        && data.getUnit() != null
                                        && !data.getUnit().isBlank()
                                        && !expected.equals(data.getUnit())) {
                                    throw QueryFailure.knowledge();
                                }
                            }
                            // 输出限制核验通过前不把业务数据写入平台库。
                            output.checkResult(rules, data, json);
                            var issued = prepared.reasoning().plan();
                            if (issued.program() != null
                                    || "STATE_END".equals(issued.operation())
                                    || "STATE_AVG".equals(issued.operation())) {
                                // 截断的原始汇总不允许用于分母、连续判断或排名。
                                if (data.isTruncated()) {
                                    throw QueryFailure.resource();
                                }
                                runAccess.verifyBinding(
                                        row, binding, signature, basis.source().configurationId());
                                var computed = models.calculate(row.id(), issued, data.getRows());
                                var headers = new ArrayList<QueryColumnVO>();
                                if (computed.timed()) {
                                    headers.add(new QueryColumnVO("date", "统计期间"));
                                }
                                if (computed.grouped()) {
                                    headers.add(new QueryColumnVO("dimension", "分组"));
                                }
                                headers.add(new QueryColumnVO("value", "分析结果"));
                                data.setColumns(headers);
                                data.setRows(computed.rows());
                                data.setSeries(null);
                                output.checkResult(rules, data, json);
                            }
                        } catch (QueryFailure rejected) {
                            // 已完整收到 JDBC 结果。交付核验拒绝不能把已知执行误记为回执不明。
                            stop(row, rejected.state(), "SUCCEEDED", rejected.diagnostic(), signature, null);
                            return true;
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
        } else if ("EXECUTING".equals(latest.state())) {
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
     * 基于原轮次的澄清使用同一等待和取消检查。
     */
    private void waitForAnswer(Request row, String text) {
        if (text == null || text.isBlank() || requests.waitForAnswer(row.id(), row.runVersion(), text.strip()) != 1) {
            // 只接受当前代次且仍处于可澄清状态的请求。
            throw QueryFailure.knowledge();
        }
    }

    /**
     * 只在同一发布中查找候选。计划指定的指标存在时，只匹配其确切依据。
     */
    private List<QueryCorpus.Basis> matchingBases(Scope scope, QueryProtocol.Plan plan) {
        if (plan.fields() == null) {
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
            // 所有 SQL 引用都必须来自本轮获准的表，缺失的字段身份不能绕过这一步。
            var referenced = new ArrayList<>(plan.fields());
            for (var condition : plan.filters()) {
                referenced.add(condition == null ? null : condition.field());
            }
            if (plan.time() != null) {
                referenced.add(plan.time().field());
            }
            if (plan.grouping() != null) {
                referenced.add(plan.grouping().field());
            }
            if (sameBinding.isEmpty()
                    || referenced.stream().anyMatch(field -> field == null || !tables.contains(field.table()))) {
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
        var requiredScope = QueryCorpus.scopeFields(plan);
        if (requiredScope.contains(null)) {
            // 绑定后的筛选或分组必须提供确切物理列。
            throw QueryFailure.knowledge();
        }
        var matching = (named.isEmpty() ? sameBinding : named)
                .stream()
                        .filter(value -> plan.fields().stream().allMatch(value.labels()::containsKey))
                        .filter(value -> plan.grouping() == null
                                || value.labels().containsKey(plan.grouping().field()))
                        .toList();
        boolean completeScope =
                matching.stream().anyMatch(value -> requiredScope.stream().allMatch(value.labels()::containsKey));
        if (!completeScope && !named.isEmpty()) {
            // 只有独立片段均无法覆盖范围时才补同版依据；保留原编译失败的精确诊断和候选顺序。
            var composed = QueryCorpus.scopedBases(named, sameBinding, plan);
            if (!composed.isEmpty()) {
                matching = composed;
            }
        }
        if (matching.isEmpty()) {
            // 找不到本发布支持指定投影及范围的候选时，不能换用另一发布。
            throw QueryFailure.knowledge();
        }
        return matching;
    }

    /**
     * 执行资格与原始 SQL 血缘由平台持有，任何回包都不能扩大目录、历史或参数范围。
     */
    private QueryCandidate compile(
            Scope scope,
            QueryModels.Resolution result,
            QueryProtocol.MemoryTurn prior,
            Request row,
            String signature,
            QueryProtocol.Intent intent,
            List<OutputRuleVO> rules,
            boolean includeActual) {
        if (result.action() == QueryModels.Next.WAIT) {
            waitForAnswer(row, output.readableClarification(rules, result.prompt()));
            return null;
        }
        if (result.action() == QueryModels.Next.GAP) {
            throw QueryFailure.evidence(true);
        }
        if (result.action() == QueryModels.Next.UNSUPPORTED_TIME_WINDOWS) {
            // 规划或参数修正后仍不能表达全部时间窗口，不得编译业务 SQL。
            throw QueryFailure.unsupportedDefinition(result.action().name());
        }
        var plan = result.plan();
        if (result.action() != QueryModels.Next.READY
                || plan == null
                || !"READY".equals(plan.decision())
                || plan.filters() == null
                || result.conditions() == null
                || plan.section() != null
                || result.retain() && result.previousId() == null) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        QueryUsage usage = null;
        if (result.previousId() != null) {
            if (prior == null || !prior.requestId().equals(result.previousId())) {
                throw QueryFailure.knowledge();
            }
            usage = runAccess.asActor(row, () -> context.executionUsage(row, signature, prior));
            if (usage == null) {
                throw QueryFailure.knowledge();
            }
        }
        var available = new ArrayList<QueryCandidate>();
        QueryFailure last = QueryFailure.knowledge();
        for (var basis : matchingBases(scope, plan)) {
            try {
                if (result.retain()) {
                    // 原物理对象和关系修订全部固定，获取失败不得改用其他同名对象。
                    basis = usage.historicalBasis(basis, prior.plan());
                    if (basis == null) {
                        continue;
                    }
                }
                var compiler = new QuerySql();
                var bound = compiler.applyMetricFilters(basis, plan);
                // 计划、声明的参数和强制约束必须能逐项对账，不能在 Java 悄悄修补。
                if (!bound.equals(plan) || !plan.filters().containsAll(result.conditions())) {
                    continue;
                }
                var allowed = new ArrayList<>(result.conditions());
                allowed.addAll(compiler.provenFixedFilters(basis, plan));
                if (!allowed.containsAll(plan.filters())) {
                    continue;
                }
                var compiled = jdbc.compile(basis, plan);
                if (result.retain() && !usage.sameHistoricalScope(compiled.usage())) {
                    continue;
                }
                var parameters = new QueryUsage.ParameterUse(
                        result.previousId() == null ? List.of() : List.of(result.previousId()),
                        !plan.filters().isEmpty());
                var review = intent == null || intent.conditions() == null
                        ? null
                        : new QueryProtocol.SelectionReview(
                                intent.conditions(),
                                result.conditions(),
                                List.of(),
                                QueryCandidate.candidateEvidence(basis, plan, compiled, includeActual));
                available.add(new QueryCandidate(plan, basis, compiled, parameters, review));
            } catch (QueryFailure failure) {
                // 只排除无法绑定的物理候选，权限、模型和运行故障必须立即返回。
                if (!"KNOWLEDGE_INSUFFICIENT".equals(failure.state()) && !"OUT_OF_SCOPE".equals(failure.state())) {
                    throw failure;
                }
                last = failure;
            }
        }
        if (available.isEmpty()) {
            throw last;
        }
        var selected = QueryTableSelection.select(
                available.stream().map(QueryCandidate::compiled).toList(), scope.requiredObjects());
        if (selected.isEmpty()) {
            waitForAnswer(row, TABLE_CLARIFICATION);
            return null;
        }
        var chosen = available.get(selected.getAsInt());
        for (var candidate : available) {
            if (candidate != chosen
                    && !chosen.sameOutcome(
                            candidate,
                            new QueryTextComparison(
                                    jdbc,
                                    () -> runAccess.requireRules(row, signature),
                                    plan.filters().stream()
                                            .filter(term -> Boolean.TRUE.equals(term.member()))
                                            .map(QueryProtocol.Condition::value)
                                            .toList()))) {
                throw QueryFailure.knowledge();
            }
        }
        return chosen;
    }

    /**
     * 澄清和任务恢复都沿用请求接收时的北京时间日期。
     */
    private LocalDate businessDay(QueryProtocol.Memory memory) {
        return Instant.parse(memory.timeAnchor())
                .atZone(ZoneId.of("Asia/Shanghai"))
                .toLocalDate();
    }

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
            var bindings = row.validation()
                    ? corpus.bindings(row.sourceId(), runAccess.trial(row))
                    : corpus.bindings(row.sourceId());
            if (bindings.isEmpty()) {
                // 没有生效知识时确立来源级缺口，不调用模型猜测原因。
                throw QueryFailure.noPublishedKnowledge();
            }
            var memory = memory(row, signature);
            int workflow = models.workflowVersion();
            var frozen = new RunInput(
                    signature,
                    memory,
                    bindings,
                    QueryProtocol.unified(workflow) ? 0L : models.revision("sql-generate"),
                    models.revision("sql-semantic-check"),
                    noRules ? null : models.revision("output-meaning"),
                    QueryProtocol.unified(workflow) ? null : models.repairRevision(),
                    models.revision("intent"),
                    memory.earlier().isEmpty() ? 0L : models.historySummaryRevision(),
                    null,
                    models.rerankRevision(),
                    null,
                    null,
                    null,
                    List.of(),
                    workflow);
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
    private PreparedHistory history(
            Request row, String signature, RunInput frozen, QueryModels.Run run, List<String> earlier) {
        var memory = frozen.memory();
        var revision = frozen.historySummaryRevision();
        if (revision == null || memory.earlier().isEmpty()) {
            // 旧版冻结轮次及无早期历史的轮次沿用原输入。
            return new PreparedHistory(memory, null);
        }
        SummaryDecision decision = frozen.historySummary();
        if (decision == null) {
            // 同一原输入确定性消除已纠正的旧条件，缺少模型时仍有可用摘要。
            var input = QueryHistorySummary.input(memory, earlier);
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
        // 只在快照已持久化且授权复验通过后调用内部纯计算，禁止在持锁事务中等待网络。
        var series = explanations.series(row);
        String summary = null;
        if (series != null) {
            var rules = runAccess.requireRules(row, row.ruleSignature());
            output.checkResult(rules, json.read(row.result(), QueryDataVO.class), json);
            summary = explanations.compute(row.id(), series);
        }
        var preparedSummary = summary;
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
            // 展示前再次校验计算说明，快照发生变化时不得使用旧说明。
            var text = Objects.equals(row.result(), captured.result()) ? preparedSummary : null;
            if (text != null) {
                output.checkDisclosure(rules, text);
            }
            if (!row.validation()) {
                // 验收只核对真实交付，不创建用户可见的解释或额外外发任务。
                explanations.initial(requests.get(row.id()), text);
            }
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
        if (latest == null || latest.runVersion() != row.runVersion()) {
            // 原轮次已移除或被接管，旧工作者无权结算新台账。
            return;
        }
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
