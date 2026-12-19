package com.dataocean.module.query.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.model.service.ModelInvocation;
import com.dataocean.module.model.service.ModelRegistry;
import com.dataocean.module.model.service.ModelRegistry.RevisionReference;
import com.dataocean.module.query.entity.dto.QueryContextInputDTO;
import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO;
import com.dataocean.module.query.entity.dto.QueryExplanationInputDTO;
import com.dataocean.module.query.entity.dto.QueryModelInputDTO;
import com.dataocean.module.query.entity.dto.QueryRerankInputDTO;
import com.dataocean.module.query.entity.vo.QueryExplanationSelectionVO;
import com.dataocean.module.query.mapper.QueryAiStepMapper;
import com.dataocean.module.query.service.QueryProtocol.Check;
import com.dataocean.module.query.service.QueryProtocol.HistorySummary;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.Index;
import com.dataocean.module.query.service.QueryProtocol.Intent;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.RerankOrder;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import lombok.extern.slf4j.Slf4j;

/**
 * 问数使用固定的模型节点修订，并通过内部服务身份调用。
 */
@Service
@Slf4j
class QueryModels {

    /**
     * 标准模型节点单次调用上限，实际时限还受固定模型配置约束。
     */
    static final int MODEL_TIMEOUT_SECONDS = 28;

    /**
     * 可选历史节点使用更短的机器调用时限，降低可选调用的等待成本。
     */
    private static final String HISTORY_PATH = "/history-summary";

    /**
     * 可选重排使用与摘要相同的短机器调用预算。
     */
    private static final String RERANK_PATH = "/rerank";

    /**
     * 所有新轮次都会冻结这三个节点，按实际流程依次核验。
     */
    private static final List<RequiredNode> REQUIRED_NODES = List.of(
            new RequiredNode("intent", "问题理解", ErrorCode.QUERY_INTENT_UNAVAILABLE),
            new RequiredNode("sql-generate", "SQL 生成", ErrorCode.QUERY_REQUIRED_NODE_UNAVAILABLE),
            new RequiredNode("sql-semantic-check", "SQL 意图语义核对", ErrorCode.QUERY_REQUIRED_NODE_UNAVAILABLE));

    /**
     * 只有存在有效输出限制时才需要独立的结果含义复核。
     */
    private static final RequiredNode OUTPUT_MEANING =
            new RequiredNode("output-meaning", "输出含义识别", ErrorCode.QUERY_REQUIRED_NODE_UNAVAILABLE);

    /**
     * 保持现有受认证地址、短超时和不跟随重定向。
     */
    private final ObjectProvider<RestClient> worker;
    /**
     * 模型使用平台节点的当前固定修订。
     */
    private final ModelRegistry models;
    /**
     * 已发出的外部动作在正式库留痕，恢复时只查询回执。
     */
    private final QueryAiStepMapper steps;
    /**
     * 各次内部调用复用本机 HTTP 连接与固定有界预算。
     */
    private final JdkClientHttpRequestFactory factory;

    /**
     * 可选模型不可用时应及时回退。
     */
    private final JdkClientHttpRequestFactory optionalFactory;

    /**
     * 复用内部模型客户端及各类调用的有界预算。
     */
    QueryModels(
            @Qualifier("modelTestPythonClient") ObjectProvider<RestClient> worker,
            ModelRegistry models,
            QueryAiStepMapper steps) {
        this.worker = worker;
        this.models = models;
        this.steps = steps;
        var client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        this.factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(32));
        this.optionalFactory = new JdkClientHttpRequestFactory(client);
        optionalFactory.setReadTimeout(Duration.ofSeconds(12));
    }

    /**
     * 同一次查询的节点由真实请求、执行代次及是否完成澄清确定。
     */
    record Run(String id, int version, boolean clarified) {
        /**
         * 恢复新代次保持原外发动作，用户补充才形成新阶段内容。
         */
        String key(String step) {
            return clarified ? step + "-clarified" : step;
        }
    }

    /**
     * 异步执行前确认内部模型服务客户端仍可用。
     */
    void requireWorker() {
        if (worker.getIfAvailable() == null) {
            // 客户端缺失时结束模型步骤，由任务层结算失败。
            throw QueryFailure.modelUnavailable();
        }
    }

    /**
     * 提交和来源列表共用的受控阻断原因。
     *
     * @param code 已公开的问数业务码
     * @param reason 可向当前提问者展示的固定原因
     */
    record SubmissionBlock(ErrorCode code, String reason) {}

    /**
     * 一次配置核验保留共用及受输出限制来源各自的结果。
     *
     * @param common 所有新轮次的阻断原因，可为空
     * @param restricted 需要输出复核时的额外阻断原因，可为空
     */
    record Readiness(SubmissionBlock common, SubmissionBlock restricted) {

        /**
         * 共用节点不可用时优先反馈，输出限制只影响对应来源。
         */
        SubmissionBlock block(boolean hasOutputRules) {
            return common != null ? common : hasOutputRules ? restricted : null;
        }
    }

    /**
     * 提交新轮次前检查来源按现有输出规则实际需要的模型配置。
     */
    void requireReady(boolean hasOutputRules) {
        var block = readiness(hasOutputRules).block(hasOutputRules);
        if (block != null) {
            // 只返回固定原因，配置中的地址和凭据不进入接口。
            throw new BizIllegalException(block.code(), block.reason());
        }
    }

    /**
     * 同一次配置检查复用已经核验的模型修订，不读取凭据或发起模型请求。
     */
    Readiness readiness(boolean checkOutput) {
        if (worker.getIfAvailable() == null) {
            // 问数内部服务未配置时，保留现有服务不可用业务码。
            return new Readiness(new SubmissionBlock(ErrorCode.QUERY_INTENT_UNAVAILABLE, "问数服务暂不可用"), null);
        }
        var verified = new HashSet<Long>();
        for (var node : REQUIRED_NODES) {
            // 所有新轮次共用的首个阻断原因适用于当前来源列表。
            var block = checkNode(node, verified);
            if (block != null) {
                // 核对失败后无需再检查仅受输出限制的分支。
                return new Readiness(block, null);
            }
        }
        return new Readiness(null, checkOutput ? checkNode(OUTPUT_MEANING, verified) : null);
    }

    /**
     * 核对节点是否有可用模型修订，源端异常只映射到该节点的固定名称。
     */
    private SubmissionBlock checkNode(RequiredNode node, Set<Long> verified) {
        try {
            long revision = models.requireBinding(node.code());
            if (verified.add(revision)) {
                // 同一个模型分配到多个节点时，当前修订和目的地只核验一次。
                models.verifyActive(revision);
            }
            return null;
        } catch (BizIllegalException unavailable) {
            // 每个节点只展示预定义标题及业务码。
            return new SubmissionBlock(node.blockCode(), "问数服务暂不可用，" + node.title() + "节点暂无可用模型。");
        }
    }

    /**
     * 接收新轮次所需的具体模型分配。
     *
     * @param code 节点配置中的固定编号
     * @param title 提问者可见的节点名称
     * @param blockCode 节点不可用时的问数业务码
     */
    private record RequiredNode(String code, String title, ErrorCode blockCode) {}

    /**
     * 取稳定节点快照，任务内不换提供方重试。
     */
    long revision(String node) {
        try {
            return models.requireBinding(node);
        } catch (BizIllegalException unconfigured) {
            // 权威模型目录缺少当前节点属于配置失败，与业务知识缺口分开。
            throw QueryFailure.modelUnavailable();
        }
    }

    /**
     * 修正节点只在需要重规划时必需，冻结时用零保留未配置事实。
     */
    long repairRevision() {
        Long selected = models.activeBinding("sql-repair");
        return selected == null ? 0L : selected;
    }

    /**
     * 允许无摘要配置的环境继续使用结构化历史。
     */
    long historySummaryRevision() {
        Long selected = models.activeBinding(ModelRegistry.HISTORY_SUMMARY);
        return selected == null ? 0L : selected;
    }

    /**
     * 未配置重排时仍可使用已经核验的召回候选。
     */
    long rerankRevision() {
        Long selected = models.activeBinding(ModelRegistry.RAG_RERANK);
        return selected == null ? 0L : selected;
    }

    /**
     * 澄清前后共用原问题和旧轮次，摘要只发起一次。
     */
    HistorySummary summarize(Run run, long revision, int seconds, String question, Memory memory) {
        return contextStep(
                run,
                ModelRegistry.HISTORY_SUMMARY,
                HISTORY_PATH,
                revision,
                Math.min(9, seconds),
                question,
                memory,
                null,
                null,
                HistorySummary.class);
    }

    /**
     * 使用问题理解自己的配置整理检索表述，恢复时回读同一阶段的已登记结果。
     */
    Intent understand(Run run, long revision, int seconds, String question, Memory memory) {
        return understood(run, run.key("intent"), revision, seconds, question, memory, null, null);
    }

    /**
     * 单独核对澄清原文，使用独立回执避免与拼接式旧请求混用。
     */
    Intent understandSupplement(Run run, long revision, int seconds, String supplement, Memory memory) {
        return understandSupplement(run, revision, seconds, supplement, memory, null, null);
    }

    /**
     * 允许补充理解读取实际澄清问题，已登记的旧版节点仍用原输入。
     */
    Intent understandSupplement(
            Run run,
            long revision,
            int seconds,
            String supplement,
            Memory memory,
            String clarification,
            String originalQuestion) {
        return understood(
                run,
                run.key("supplement-scope"),
                revision,
                seconds,
                supplement,
                memory,
                clarification,
                originalQuestion);
    }

    /**
     * 原问和补充使用同一配置及范围协议。
     */
    private Intent understood(
            Run run,
            String step,
            long revision,
            int seconds,
            String text,
            Memory memory,
            String clarification,
            String originalQuestion) {
        var intent = contextStep(
                run,
                step,
                "/intent",
                revision,
                Math.min(28, seconds),
                text,
                memory,
                clarification,
                originalQuestion,
                Intent.class);
        var query = intent.retrievalQuery();
        if (query == null || query.isBlank() || query.codePointCount(0, query.length()) > 600) {
            // 旧版或异常响应不能作为下一步检索输入。
            throw QueryFailure.technical();
        }
        var dimension = intent.scopeReference();
        if (dimension != null && (dimension.isBlank() || dimension.length() > 80 || !text.contains(dimension))) {
            // 模型只能回指用户实际提到的维度。
            throw QueryFailure.technical();
        }
        return new Intent(
                query.strip(),
                intent.conditions(),
                intent.ambiguous(),
                intent.ambiguity(),
                dimension,
                clarification == null || originalQuestion == null ? null : intent.resolvesClarification(),
                intent.goal());
    }

    /**
     * 上下文节点恢复只读取冻结修订及原输入的回执，无需传递模型凭据。
     */
    private <T> T contextStep(
            Run run,
            String step,
            String path,
            long revision,
            int seconds,
            String question,
            Memory memory,
            String clarification,
            String originalQuestion,
            Class<T> type) {
        boolean lookup = lookupIssuedStep(run, step);
        var reference = new QueryContextInputDTO<>(
                models.revisionReference(revision), question, memory, clarification, originalQuestion);
        if (lookup) {
            // 只有已登记的实际结果可恢复，不能重新外发。
            return call(run.id(), step, true, path, reference, type);
        }
        var input = new QueryContextInputDTO<>(
                invocation(revision, seconds, path), question, memory, clarification, originalQuestion);
        return callFirst(run, step, path, input, reference, type);
    }

    /**
     * 召回回读核对固定向量修订及索引内容，首发才为每个修订读取调用配置。
     */
    List<Hit> retrieve(Run run, String question, List<Index<RevisionReference>> indexes, int seconds) {
        var step = run.key("retrieve");
        boolean lookup = lookupIssuedStep(run, step);
        var receipt = Map.of("question", question, "indexes", indexes, "remainingSeconds", seconds);
        if (lookup) {
            // 检查点核对初次使用的索引和向量模型身份。
            return List.of(call(run.id(), step, true, "/retrieve", receipt, Hit[].class));
        }
        var configurations = indexes.stream()
                .map(Index::embedding)
                .distinct()
                .collect(Collectors.toMap(
                        reference -> reference,
                        reference -> invocation(
                                Long.parseLong(reference.revisionId()), Math.min(16, seconds), "/retrieve")));
        var invocationIndexes = indexes.stream()
                .map(index -> new Index<>(
                        index.binding(),
                        index.candidate(),
                        index.revision(),
                        index.fingerprint(),
                        index.collection(),
                        index.fragments(),
                        configurations.get(index.embedding())))
                .toList();
        var input = Map.of("question", question, "indexes", invocationIndexes, "remainingSeconds", seconds);
        return List.of(callFirst(run, step, "/retrieve", input, receipt, Hit[].class));
    }

    /**
     * 每个召回阶段只发一次真实排序请求，凭据不进入回执查询。
     */
    RerankOrder rerank(Run run, long revision, int seconds, String query, List<String> texts) {
        var step = run.key(ModelRegistry.RAG_RERANK);
        boolean lookup = lookupIssuedStep(run, step);
        var receipt = new QueryRerankInputDTO<>(models.revisionReference(revision), query, texts);
        if (lookup) {
            // 已登记过的阶段只读原检查点，即使当前模型配置被停用也无需凭据。
            return call(run.id(), step, true, RERANK_PATH, receipt, RerankOrder.class);
        }
        var input = new QueryRerankInputDTO<>(invocation(revision, Math.min(9, seconds), RERANK_PATH), query, texts);
        return callFirst(run, step, RERANK_PATH, input, receipt, RerankOrder.class);
    }

    /**
     * 生成受控运算与业务条件。
     */
    Plan plan(
            Run run,
            long revision,
            int seconds,
            String question,
            List<QueryEvidenceSnippetDTO> evidence,
            List<OutputRuleVO> rules,
            Memory memory) {
        return step(run, "plan", revision, seconds, question, evidence, rules, null, memory, null, null, Plan.class);
    }

    /**
     * 新轮次向规划节点提供与发布证据分开的用户条件。
     */
    Plan plan(
            Run run,
            long revision,
            int seconds,
            String question,
            List<QueryEvidenceSnippetDTO> evidence,
            List<OutputRuleVO> rules,
            Memory memory,
            Intent intent) {
        return step(run, "plan", revision, seconds, question, evidence, rules, null, memory, intent, null, Plan.class);
    }

    /**
     * 提交一次确定因类型不匹配被拒绝的提议，同一动作恢复时仍用原回执。
     */
    Plan repairParameter(
            Run run,
            long revision,
            int seconds,
            String question,
            List<QueryEvidenceSnippetDTO> evidence,
            List<OutputRuleVO> rules,
            Plan previous,
            Memory memory,
            Intent rankIntent) {
        return step(
                run,
                "repair-parameter",
                revision,
                seconds,
                question,
                evidence,
                rules,
                previous,
                memory,
                rankIntent,
                null,
                Plan.class);
    }

    /**
     * 从独立节点取得语义与当前输出条件的明确判断。
     */
    String check(
            Run run,
            String kind,
            long revision,
            int seconds,
            String question,
            List<QueryEvidenceSnippetDTO> evidence,
            List<OutputRuleVO> rules,
            Plan plan,
            Memory memory) {
        return step(run, kind, revision, seconds, question, evidence, rules, plan, memory, null, null, Check.class)
                .decision();
    }

    /**
     * 独立复核实际查询范围与未采用候选的排除原因。
     */
    String checkSelection(
            Run run,
            long revision,
            int seconds,
            String question,
            List<QueryEvidenceSnippetDTO> evidence,
            List<OutputRuleVO> rules,
            Plan plan,
            Memory memory,
            QueryProtocol.SelectionReview selection,
            Intent rankIntent) {
        return step(
                        run,
                        "semantic",
                        revision,
                        seconds,
                        question,
                        evidence,
                        rules,
                        plan,
                        memory,
                        rankIntent,
                        selection,
                        Check.class)
                .decision();
    }

    /**
     * 首次语义复核确有格式错误时，以原修订和原证据登记一份独立回执。
     */
    String retrySemantic(
            Run run,
            long revision,
            int seconds,
            String question,
            List<QueryEvidenceSnippetDTO> evidence,
            List<OutputRuleVO> rules,
            Plan plan,
            Memory memory,
            QueryProtocol.SelectionReview selection,
            Intent rankIntent) {
        return step(
                        run,
                        "semantic-retry",
                        revision,
                        seconds,
                        question,
                        evidence,
                        rules,
                        plan,
                        memory,
                        rankIntent,
                        selection,
                        Check.class)
                .decision();
    }

    /**
     * 模型只选择已获准的结果事实，保留现有调用回执与说明修订。
     */
    List<Integer> explain(String id, int attempt, long revision, int seconds, String scope, List<String> facts) {
        var step = "explanation-" + attempt;
        boolean lookup = steps.issueExplanation(id, attempt, step) != 1;
        if (lookup && !steps.canLookupExplanation(id, attempt, step)) {
            // 修订已经停止或租约过期时，不能在 Python 为它登记回读身份。
            throw new QueryFailure("RECOVERY_PENDING");
        }
        var input = new QueryExplanationInputDTO(models.invocation(revision, seconds), scope, facts);
        return call(id, step, lookup, "/explanation", input, QueryExplanationSelectionVO.class)
                .getFactIds();
    }

    /**
     * 当前部署、固定版本和单次时限约束实际调用。
     */
    private <T> T step(
            Run run,
            String kind,
            long revision,
            int seconds,
            String question,
            List<QueryEvidenceSnippetDTO> evidence,
            List<OutputRuleVO> rules,
            Plan plan,
            Memory memory,
            Intent intent,
            QueryProtocol.SelectionReview selection,
            Class<T> type) {
        var step = run.key(kind);
        boolean lookup = lookupIssuedStep(run, step);
        var ruleText = rules.stream()
                .map(OutputRuleVO::getContent)
                .filter(content -> OutputRuleSupport.protectedColumn(content) == null)
                .toList();
        // 首次派发和恢复使用同一个经原文核对的目标，避免更换检查点输入。
        var terms = intent == null ? null : intent.conditions();
        var goal = intent == null ? null : intent.goal();
        var reference = new QueryModelInputDTO<>(
                models.revisionReference(revision), question, evidence, ruleText, plan, memory, terms, selection, goal);
        if (lookup) {
            // 旧回执使用原输入和修订匹配指纹。
            return call(run.id(), step, true, "/model/" + kind, reference, type);
        }
        var input = new QueryModelInputDTO<>(
                invocation(revision, Math.min(28, seconds), "/model/" + kind),
                question,
                evidence,
                ruleText,
                plan,
                memory,
                terms,
                selection,
                goal);
        return callFirst(run, step, "/model/" + kind, input, reference, type);
    }

    /**
     * 只在取到首次派发许可后获取凭据，模型停用时按实际节点诊断。
     */
    private ModelInvocation invocation(long revision, int seconds, String path) {
        try {
            return models.invocation(revision, seconds);
        } catch (BizIllegalException unavailable) {
            // 回读从不进入模型启停与凭据检查。
            throw QueryFailure.step(phase(path), "MODEL_CONFIGURATION_UNAVAILABLE");
        }
    }

    /**
     * 区分重复登记和失去租约，防止旧工作者在 Redis 抢先封住尚未外发的步骤。
     */
    private boolean lookupIssuedStep(Run run, String step) {
        if (steps.issue(run.id(), run.version(), step) == 1) {
            // 首次登记成功可以派发实际节点。
            return false;
        }
        if (!steps.canLookup(run.id(), run.version(), step)) {
            // 新代次自行领取或处理停止，旧代次无需接触检查点。
            throw new QueryFailure("RECOVERY_PENDING");
        }
        return true;
    }

    /**
     * 下游明确未申请派发时撤回当前登记，由原轮次退避后重新核权并申请。
     */
    private <T> T callFirst(Run run, String step, String path, Object input, Object receipt, Class<T> type) {
        try {
            // 首发仍保留独立的无凭据回读参数。
            return call(run.id(), step, false, path, input, receipt, type);
        } catch (QueryFailure failure) {
            if (!"QUERY_CHECKPOINT_NOT_STARTED".equals(failure.state())) {
                // 结果不明、已有回执和终态错误维持现有处理。
                throw failure;
            }
            steps.releaseUnstarted(run.id(), run.version(), step);
            throw new QueryFailure("RECOVERY_PENDING");
        }
    }

    /**
     * 机器间 HTTP 断连后仅核对已有回执，避免未知窗口重复外发。
     */
    private <T> T call(String id, String step, boolean lookup, String path, Object input, Class<T> type) {
        return call(id, step, lookup, path, input, input, type);
    }

    /**
     * 首次派发断连时使用指定的回读输入，同一阶段不会再次外发模型请求。
     */
    private <T> T call(
            String id, String step, boolean lookup, String path, Object input, Object receipt, Class<T> type) {
        try {
            return send(id, step, lookup, path, input, type);
        } catch (RestClientResponseException rejected) {
            int status = rejected.getStatusCode().value();
            if (!lookup && status == 503 && "QUERY_CHECKPOINT_NOT_STARTED".equals(responseDetail(rejected))) {
                // 已认证的首发响应确认未触及派发登记，不能用回读制造结束结论。
                throw new QueryFailure("QUERY_CHECKPOINT_NOT_STARTED");
            }
            if (!lookup && (status >= 500 || status == 425 || status == 409)) {
                // 外发接口报错仍可能已经保存回执，使用原输入回查一次。
                return call(id, step, true, path, receipt, type);
            }
            if (status >= 500 || status == 425) {
                // 服务暂不可用或原节点仍在运行，保留原轮次继续核实。
                throw new QueryFailure("RECOVERY_PENDING");
            }
            String detail = responseDetail(rejected);
            if ("QUERY_CHECKPOINT_UNAVAILABLE".equals(detail) || "QUERY_STEP_OUTCOME_UNKNOWN".equals(detail)) {
                // 已登记的旧版暂缺回执同样进入恢复等待。
                throw new QueryFailure("RECOVERY_PENDING");
            }
            if (status == 410 && "QUERY_STEP_UNRECOVERABLE".equals(detail)) {
                // 执行端已确认没有活动节点，也没有可用的检查点。
                throw QueryFailure.step(phase(path), "QUERY_STEP_UNRECOVERABLE");
            }
            log.info("问数内部节点失败，request={}，step={}，http={}", id, step, status);
            if (status == 409 && "QUERY_STEP_CONFLICT".equals(detail)) {
                // Redis 已核实原输入或固定修订与本次回读不一致。
                throw QueryFailure.step(phase(path), "QUERY_STEP_INPUT_CHANGED");
            }
            throw QueryFailure.step(phase(path), status == 424 ? receiptDiagnostic(detail) : "QUERY_STEP_FAILED");
        } catch (RestClientException unavailable) {
            // 断连和无效回包都不能证明原节点已结束。
            if (lookup) {
                // 回读也不可用时释放工作线程，等下一次领取。
                throw new QueryFailure("RECOVERY_PENDING");
            }
            return call(id, step, true, path, receipt, type);
        }
    }

    /**
     * 从内部响应读取固定约定的错误字段，无法转换时采用通用失败类别。
     */
    private String responseDetail(RestClientResponseException rejected) {
        try {
            var error = rejected.getResponseBodyAs(StepError.class);
            return error == null ? "" : Objects.toString(error.detail(), "");
        } catch (RestClientException | IllegalStateException invalidResponse) {
            // 非约定响应不参与诊断映射，正文不进入日志。
            return "";
        }
    }

    /**
     * 只放行已落盘的已知模型失败类别，异常文本不作为诊断码使用。
     */
    private String receiptDiagnostic(String detail) {
        return switch (detail) {
            case "TIMEOUT" -> "QUERY_STEP_TIMEOUT";
            case "MODEL_INVALID_RESPONSE" -> "MODEL_FORMAT";
            case "MODEL_AUTH",
                    "MODEL_RATE_LIMIT",
                    "MODEL_FORMAT",
                    "MODEL_RESULT_UNKNOWN",
                    "MODEL_SEMANTIC_RESPONSE_INVALID",
                    "MODEL_RECORD_UNAVAILABLE",
                    "MODEL_CONFIGURATION_UNAVAILABLE" -> detail;
            default -> "QUERY_STEP_FAILED";
        };
    }

    /**
     * Python 内部接口统一使用的受控错误字段。
     *
     * @param detail 服务端的固定错误类别
     */
    private record StepError(String detail) {}

    /**
     * 将原节点地址映射为失败阶段，恢复时可以回读已走过的阶段。
     */
    private String phase(String path) {
        return switch (path) {
            case "/model/plan", "/model/repair-parameter" -> "GENERATING";
            case "/model/semantic", "/model/semantic-retry", "/model/output" -> "CHECKING";
            default -> "RETRIEVING";
        };
    }

    /**
     * 私有内容、凭据与响应正文不进入日志。
     */
    private <T> T send(String id, String step, boolean lookup, String path, Object input, Class<T> type) {
        var result = worker.getObject()
                .mutate()
                .requestFactory(HISTORY_PATH.equals(path) || RERANK_PATH.equals(path) ? optionalFactory : factory)
                .build()
                .post()
                .uri("/internal/v1/query" + path)
                .header("X-Query-Id", id)
                .header("X-Query-Step", step)
                .header("X-Query-Lookup", Boolean.toString(lookup))
                .body(input)
                .retrieve()
                .body(type);
        if (result == null) {
            // 空回包缺少节点结果，仍可尝试读原回执。
            throw new RestClientException("问数节点回包为空");
        }
        return result;
    }
}
