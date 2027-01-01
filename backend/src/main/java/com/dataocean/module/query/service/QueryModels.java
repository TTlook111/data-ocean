package com.dataocean.module.query.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.governance.service.SemanticCatalog;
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
import com.dataocean.module.query.service.QueryProtocol.RunInput;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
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

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 问数使用固定的模型节点修订，并通过内部服务身份调用。
 */
@Service
@Slf4j
class QueryModels {

    /**
     * 机器回包使用独立严格解析器，不能因浏览器接口的宽松配置接受额外 SQL、重复键或隐式转换。
     */
    private static final JsonMapper RESPONSES = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build();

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
     * 常规查询仅要求理解和语义复核，生成模型在需要额外规划时才要求可用。
     */
    private static final List<RequiredNode> REQUIRED_NODES = List.of(
            new RequiredNode("intent", "问题理解", ErrorCode.QUERY_INTENT_UNAVAILABLE),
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
     * 处理代次只控制租约，补充序号决定同一请求中的回执身份。
     */
    record Run(String id, int version, int round, Integer workflowVersion) {
        /**
         * 兼容旧回读和不需要工作流版本的单节点。
         */
        Run(String id, int version, int round) {
            this(id, version, round, null);
        }

        /**
         * 首次补充继续沿用既有步骤名和检查点。
         */
        boolean clarified() {
            return round > 0;
        }

        /**
         * 只有新答复增加序号。该位置只写入内部步骤决定，不使用用户输入拼接路径。
         */
        String answerPath(String property) {
            return "$.clarifications[" + (round - 1) + "]." + property;
        }

        /**
         * 恢复新代次保持原外发动作，用户补充才形成新阶段内容。
         */
        String key(String step) {
            return switch (round) {
                case 0 -> step;
                case 1 -> step + "-clarified";
                default -> step + "-clarified-" + round;
            };
        }
    }

    /**
     * 首次受理仅冻结本轮可用的模型。提案和参数修正修订只从已保存的旧请求读取。
     */
    RunInput initialInput(String signature, Memory memory, List<Long> bindings, boolean noRules) {
        return new RunInput(
                signature,
                memory,
                bindings,
                0L,
                revision("sql-semantic-check"),
                noRules ? null : revision("output-meaning"),
                null,
                revision("intent"),
                memory.earlier().isEmpty() ? 0L : historySummaryRevision(),
                null,
                rerankRevision(),
                null,
                null,
                null,
                List.of(),
                QueryProtocol.CURRENT_WORKFLOW);
    }

    /**
     * 确定性调度使用同一套执行租约、指纹、原子登记与回读机制。
     */
    QueryDispatch.Decision dispatch(Run run, QueryDispatch.Observation input) {
        return observe(
                run,
                "flow-" + input.stage().name().toLowerCase(Locale.ROOT).replace('_', '-'),
                "/dispatch",
                input,
                QueryDispatch.Decision.class);
    }

    /**
     * 同一受控观察由原步骤回读，不重复解释已确定的用户动作。
     */
    private <T> T observe(Run run, String name, String path, Object input, Class<T> type) {
        var step = run.key(name);
        return lookupIssuedStep(run, step)
                ? call(run.id(), step, true, path, input, type)
                : callFirst(run, step, path, input, input, type);
    }

    /**
     * 冻结原始输入与可用历史，不包含连接信息。
     */
    record FrameInput(String question, String supplement, String prompt, Memory memory) {}

    /**
     * Python 只能引用同一记忆范围和授权表。
     */
    record Frame(
            QueryCalendar calendar,
            QueryHistory history,
            List<QueryTableSelection.Name> targets,
            Integer first,
            List<String> earlier,
            QueryDispatch.Action action,
            String clarification) {}

    /**
     * 当前阶段可返回的封闭动作。
     */
    enum Next {
        PLAN,
        WAIT,
        READY,
        GAP,
        UNSUPPORTED_TIME_WINDOWS
    }

    /**
     * 本轮实际可用的发布字段和日期列。
     */
    record Evidence(
            QueryEvidenceSnippetDTO snippet,
            Map<String, QueryProtocol.Field> fields,
            List<QueryProtocol.Field> dates) {}

    /**
     * 生成、复用和参数修正的输入共享同一范围。
     */
    record ResolutionInput(
            Frame frame,
            FrameInput context,
            List<Evidence> evidence,
            Intent intent,
            Plan draft,
            @JsonInclude(JsonInclude.Include.NON_NULL) Presence presence) {}

    /**
     * 仅限已编译的单列筛选和同一原词的候选片段。
     */
    record MemberQuery(
            QueryProtocol.Condition condition,
            String candidate,
            @JsonInclude(JsonInclude.Include.NON_NULL) String lookupMode) {
        /** 已冻结的两值存在性比较。 */
        MemberQuery(QueryProtocol.Condition condition, String candidate) {
            this(condition, candidate, null);
        }
        /** 同一名称只验证原值，不允许引入替代参数。 */
        boolean exact() {
            return lookupMode != null && condition.value().equals(candidate);
        }
        /**
         * 核实同列、单一输入、授权规则形态与候选出处，不能由模型提案扩大取证范围。
         */
        void requireRequest(boolean fieldsOnly, boolean generated, Intent intent, Resolution source) {
            if (!fieldsOnly
                    || generated
                    || intent == null
                    || intent.changes() == null
                    || condition == null
                    || condition.value() == null
                    || condition.excluded()
                    || Boolean.TRUE.equals(condition.member())
                    || candidate == null
                    || candidate.isBlank()
                    || !condition.value().startsWith(candidate)
                    || lookupMode != null && !"TEXT".equals(lookupMode) && !"DIRECTORY".equals(lookupMode)
                    || lookupMode == null && candidate.equals(condition.value())
                    || !List.of(condition).equals(source.conditions())
                    || !source.plan().filters().contains(condition)
                    || intent.conditions() == null
                    || intent.conditions().stream()
                            .noneMatch(t -> condition.value().equals(t.value()))) {
                throw QueryFailure.planTargetMismatch();
            }
        }

        /**
         * 取证回包只允许一个等值参数变化，不得修改历史引用、单位、排序或分支。
         */
        void requireReply(Resolution source, Resolution response, Presence proof) {
            if (response.lookup() != null || response.action() == Next.PLAN) {
                // 不能用回包申请第二次探测。
                throw QueryFailure.planTargetMismatch();
            }
            var updated = response.plan();
            if (updated == null) {
                // 没有取数计划时，后续仍按等待或缺口决定处理。
                return;
            }
            var values = response.conditions();
            if (values.size() != 1
                    || Boolean.TRUE.equals(proof.ambiguous())
                    || exact() && !proof.original()
                    || proof.original() == proof.candidate()
                    || !Objects.equals(source.previousId(), response.previousId())
                    || source.retain() != response.retain()) {
                throw QueryFailure.planTargetMismatch();
            }
            var value = values.get(0);
            if (!condition.field().equals(value.field())
                    || value.excluded()
                    || Boolean.TRUE.equals(value.member())
                    || !(proof.original() ? condition.value() : candidate).equals(value.value())) {
                throw QueryFailure.planTargetMismatch();
            }
            // 仅构造对账值，实际执行仍原样使用 Python 回包。
            var plan = source.plan();
            var filters = plan.filters().stream()
                    .map(item -> item.equals(condition) ? value : item)
                    .toList();
            var expected = new Plan(
                    plan.decision(),
                    plan.clarification(),
                    plan.binding(),
                    plan.operation(),
                    plan.metric(),
                    plan.unit(),
                    plan.fields(),
                    filters,
                    plan.time(),
                    plan.grouping(),
                    plan.section(),
                    plan.factor(),
                    plan.operands());
            if (!expected.equals(updated)) {
                throw QueryFailure.planTargetMismatch();
            }
        }
    }

    /**
     * 源端只返回存在性，不复制名录。
     */
    record Presence(boolean original, boolean candidate, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean ambiguous) {
        /** 原比较不包含名录行的唯一性信息。 */
        Presence(boolean original, boolean candidate) {
            this(original, candidate, null);
        }
    }

    /**
     * 经 Python 确认的最终执行状态与参数。
     */
    record Resolution(
            Next action,
            Plan plan,
            String prompt,
            String previousId,
            boolean retain,
            List<QueryProtocol.Condition> conditions,
            @JsonInclude(JsonInclude.Include.NON_NULL) MemberQuery lookup) {
        /**
         * 旧版结果及不需要额外取证的基础查询。
         */
        Resolution(
                Next action,
                Plan plan,
                String prompt,
                String previousId,
                boolean retain,
                List<QueryProtocol.Condition> conditions) {
            this(action, plan, prompt, previousId, retain, conditions, null);
        }
    }

    /**
     * 原问不在平台解析，同一次回执用于跨阶段恢复。
     */
    Frame frame(Run run, FrameInput input) {
        var result = observe(run, "frame", "/frame", input, Frame.class);
        var calendar = result.calendar();
        if (calendar == null
                || calendar.restated()
                        && (input.supplement() == null || input.supplement().isBlank())
                || result.history() == null
                || result.targets() == null
                || result.earlier() == null
                || result.action() == null
                || !Set.of(
                                QueryDispatch.Action.UNDERSTAND,
                                QueryDispatch.Action.RECALL,
                                QueryDispatch.Action.WAIT,
                                QueryDispatch.Action.UNSUPPORTED_TIME_WINDOWS)
                        .contains(result.action())
                || (result.action() == QueryDispatch.Action.WAIT) != (result.clarification() != null)
                || result.clarification() != null
                        && (result.clarification().isBlank()
                                || result.clarification().length() > 180)) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return result;
    }

    /**
     * 只返回获准片段的列标识及物理类型，不把凭据交给规划端。
     */
    Resolution resolve(
            Run run,
            String step,
            Frame frame,
            FrameInput context,
            List<QueryCorpus.Basis> bases,
            List<QueryEvidenceSnippetDTO> snippets,
            Intent intent,
            Plan draft) {
        return resolve(run, step, frame, context, bases, snippets, intent, draft, null);
    }

    /**
     * 取证后仅在同一次获准上下文重新确定实际取值。
     */
    Resolution resolve(
            Run run,
            String step,
            Frame frame,
            FrameInput context,
            List<QueryCorpus.Basis> bases,
            List<QueryEvidenceSnippetDTO> snippets,
            Intent intent,
            Plan draft,
            Presence presence) {
        if (QueryProtocol.unified(run.workflowVersion())) {
            // 新协议不允许调用旧提案、旧回填或旧修正。
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        var evidence = authorizedEvidence(bases, snippets);
        var result = observe(
                run,
                step,
                "/resolve",
                new ResolutionInput(frame, context, evidence, intent, draft, presence),
                Resolution.class);
        return checkedResolution(result, draft);
    }

    /** 已冻结的问题理解修订仅在需要定位候选概念时外发。 */
    private record EngineInput<T>(T model, ResolutionInput input) {}

    /** 意图与结果一并保存。编译与复核读取同一次决定。 */
    record EngineReply(Intent intent, Resolution resolution) {}

    /** 第七版没有物理提案入口，补充成员证据时也不能发起模型调用。 */
    EngineReply engine(
            Run run,
            long revision,
            Frame frame,
            FrameInput context,
            List<QueryCorpus.Basis> bases,
            List<QueryEvidenceSnippetDTO> snippets,
            Intent intent,
            Presence presence) {
        var input = new ResolutionInput(frame, context, authorizedEvidence(bases, snippets), intent, null, presence);
        var step = run.key(presence == null ? "engine" : "engine-member");
        EngineReply reply;
        if (presence != null) {
            reply = observe(run, "engine-member", "/engine-member", input, EngineReply.class);
            if (!Objects.equals(reply.intent(), intent)) {
                throw QueryFailure.planTargetMismatch();
            }
        } else {
            var reference = new EngineInput<>(models.revisionReference(revision), input);
            if (lookupIssuedStep(run, step)) {
                reply = call(run.id(), step, true, "/engine", reference, EngineReply.class);
            } else {
                var request = new EngineInput<>(invocation(revision, 28, "/engine"), input);
                reply = callFirst(run, step, "/engine", request, reference, EngineReply.class);
            }
        }
        var decision = checkedResolution(reply.resolution(), null);
        if (decision.action() == Next.PLAN
                || reply.intent() == null
                || reply.intent().goal() == null
                || reply.intent().goal().answer() == null
                || reply.intent().conditions() == null
                || decision.action() == Next.READY
                        && !"KNOWLEDGE".equals(decision.plan().decision())
                        && reply.intent().changes() == null) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return reply;
    }

    /** 两代协议只共享已核权的列和日期清单，来源和顺序必须一致。 */
    private List<Evidence> authorizedEvidence(List<QueryCorpus.Basis> bases, List<QueryEvidenceSnippetDTO> snippets) {

        if (bases.size() != snippets.size()) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        var evidence = new ArrayList<Evidence>(bases.size());
        for (int i = 0; i < bases.size(); i++) {
            var basis = bases.get(i);
            var dates = basis.fields().values().stream()
                    .filter(field -> QueryCorpus.isDateField(basis, field))
                    .toList();
            evidence.add(new Evidence(snippets.get(i), basis.fields(), dates));
        }

        return evidence;
    }

    /** 验证动作的必填字段，业务含义只由 Python 决定。 */
    private Resolution checkedResolution(Resolution result, Plan draft) {
        if (result == null
                || result.action() == null
                || result.conditions() == null
                || (result.action() == Next.READY) != (result.plan() != null)
                || (result.action() == Next.WAIT) != (result.prompt() != null)
                || result.prompt() != null
                        && (result.prompt().isBlank() || result.prompt().length() > 180)
                || result.action() != Next.READY
                        && (!result.conditions().isEmpty() || result.previousId() != null || result.retain())
                || result.action() == Next.PLAN && draft != null) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return result;
    }

    /**
     * 条件角色只在模型理解和已发布字段域都取得后核对，回读不重新调用外部模型。
     */
    Intent bindScope(Run run, String question, Intent intent, List<QueryCorpus.Basis> bases) {
        var domains = bases.stream()
                .flatMap(basis -> SemanticCatalog.from(basis.facts().values()).concepts().stream())
                .filter(concept -> "COLUMN".equals(concept.kind())
                        && concept.mappings() != null
                        && !concept.mappings().isEmpty())
                .distinct()
                .toList();
        if (domains.isEmpty() || intent == null) {
            return intent;
        }
        // 只提交当前授权快照，平台不解释原话，也不改写返回的意图。
        return observe(
                run,
                "scope-binding",
                "/scope-binding",
                Map.of("question", question, "intent", intent, "domains", domains),
                Intent.class);
    }

    /**
     * 仅提交本轮候选的指标摘要。Python 不能添加片段或扩大平台的规划容量。
     */
    RerankOrder prioritize(Run run, Intent intent, List<QueryCorpus.Basis> bases) {
        var metrics = bases.stream().map(basis -> basis.snippet().getMetrics()).toList();
        return observe(run, "priority", "/priority", Map.of("intent", intent, "metrics", metrics), RerankOrder.class);
    }

    /**
     * 请求预检只携带已授权策略及原话，不申请模型凭据。
     *
     * @param question 当前原问及实际补答
     * @param policies 当前访问策略的受控标识
     * @param columns 仅用于内部核权的列称呼，不进入模型输入
     */
    private record RequestReview(
            String question,
            List<String> policies,
            List<QueryCorpus.OutputColumn> columns,
            String requested,
            QueryProtocol.Changes changes) {}

    /**
     * 受限请求必须在模型外发前获得明确许可，不能因服务失败而跳过。
     */
    void checkRequest(String id, String question, List<String> policies) {
        checkRequest(id, question, policies, List.of());
    }

    /**
     * 同一纯计算入口核对检索前策略或检索后的稳定列称呼，不申请或复用模型回执。
     */
    void checkRequest(String id, String question, List<String> policies, List<QueryCorpus.OutputColumn> columns) {
        checkRequest(id, question, policies, columns, null);
    }

    /**
     * 第五版携带已确认的候选目标，Python 负责区分内部运算与原值输出。
     */
    void checkRequest(
            String id, String question, List<String> policies, List<QueryCorpus.OutputColumn> columns, Intent intent) {
        if (policies.isEmpty() && columns.isEmpty()) {
            // 没有适用策略时不发起空核验。
            return;
        }
        requireWorker();
        var check = pure(
                id,
                "request-review",
                new RequestReview(
                        question,
                        policies,
                        columns,
                        intent == null || intent.goal() == null
                                ? null
                                : intent.goal().measure(),
                        intent == null ? null : intent.changes()),
                Check.class);
        if (!"ALLOW".equals(check.decision())) {
            // 任何非明确许可都不能继续。
            throw QueryFailure.denied();
        }
    }

    /**
     * 已核验的双列日期聚合快照，不传明细、凭据或无关业务信息。
     *
     * @param kind 执行器确定的投影类型
     * @param start 实际窗口起点
     * @param end 实际窗口终点
     * @param label 输出列标题
     * @param unit 原始显示单位
     * @param rows 原始日期及数值对
     */
    record SeriesInput(String kind, String start, String end, String label, String unit, List<List<String>> rows) {}

    /**
     * 内部服务对已授权的时间序列生成的说明。
     *
     * @param text 不适用时为空
     */
    private record SeriesSummary(String text) {}

    /**
     * 聚合后的受限输入，原始行不进入计算服务。
     */
    private record GraphInput(Plan plan, List<List<String>> rows) {}

    /**
     * 回复仅含既有轴与运算值，输出规则在交付前再次核对。
     */
    record GraphResult(boolean timed, boolean grouped, List<List<String>> rows) {}

    /**
     * 已获准的完整结果仅能在内部纯计算，不能再进入外部模型。
     */
    GraphResult calculate(String id, Plan plan, List<List<String>> rows) {
        requireWorker();
        var result = pure(id, "analysis-result", new GraphInput(plan, rows), GraphResult.class);
        if (result == null || result.rows() == null || result.rows().size() > QueryJdbc.MAX_RESULT_ROWS) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        int width = 1 + (result.timed() ? 1 : 0) + (result.grouped() ? 1 : 0);
        for (var row : result.rows()) {
            // 限制列数与单元长度，禁止计算服务增加任意输出字段。
            if (row == null
                    || row.size() != width
                    || row.stream().anyMatch(value -> value != null && value.length() > 200)) {
                throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
            }
        }
        return result;
    }

    /**
     * 直接核验机器回包，计算结果不触发供应商调用或新的 SQL 执行。
     */
    String summarizeSeries(String id, SeriesInput input) {
        requireWorker();
        var text = pure(id, "series-summary", input, SeriesSummary.class).text();
        if (text != null && (text.isBlank() || text.length() > 1000)) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return text;
    }

    /**
     * 无外部副作用的内部计算不登记模型请求，也不进入回执重放。
     */
    private <T> T pure(String id, String step, Object input, Class<T> type) {
        try {
            return send(id, step, false, "/" + step, input, type);
        } catch (RestClientException unavailable) {
            throw QueryFailure.technical("QUERY_STEP_FAILED");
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
                null,
                null,
                HistorySummary.class);
    }

    /**
     * 使用问题理解自己的配置整理检索表述，恢复时回读同一阶段的已登记结果。
     */
    Intent understand(Run run, long revision, int seconds, String question, Memory memory) {
        return understood(run, run.key("intent"), revision, seconds, question, memory, null, null, null, null);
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
            String originalQuestion,
            Integer memberCount,
            QueryProtocol.ClarificationContext prior) {
        return understood(
                run,
                run.key("supplement-scope"),
                revision,
                seconds,
                supplement,
                memory,
                clarification,
                originalQuestion,
                memberCount,
                prior);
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
            String originalQuestion,
            Integer memberCount,
            QueryProtocol.ClarificationContext prior) {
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
                memberCount,
                prior,
                Intent.class);
        if (QueryProtocol.structured(run.workflowVersion())
                && "intent".equals(step)
                && (intent.goal() == null || intent.goal().answer() == null || intent.conditions() == null)) {
            // 新任务不能在原始目标缺失后回到按原话推测运算的过渡路径。
            throw QueryFailure.step("RETRIEVING", "QUERY_PROTOCOL_INVALID");
        }
        var query = intent.retrievalQuery();
        if (query == null || query.isBlank() || query.codePointCount(0, query.length()) > 600) {
            // 旧版或异常响应不能作为下一步检索输入。
            throw QueryFailure.technical();
        }
        // 补答的维度可来自此前获准的原问。此处仅检查契约上限，保留完整回执。
        if (intent.prompt() != null
                        && (intent.prompt().isBlank() || intent.prompt().length() > 180)
                || intent.conditions() != null && intent.conditions().size() > 16) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        if (intent.resolvesClarification() != null && (clarification == null || originalQuestion == null)) {
            // 只有确实送出追问和原问的请求才允许确认答复。
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return intent;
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
            Integer memberCount,
            QueryProtocol.ClarificationContext prior,
            Class<T> type) {
        boolean lookup = lookupIssuedStep(run, step);
        var reference = new QueryContextInputDTO<>(
                models.revisionReference(revision),
                question,
                memory,
                clarification,
                originalQuestion,
                memberCount,
                prior,
                run.workflowVersion());
        if (lookup) {
            // 只有已登记的实际结果可恢复，不能重新外发。
            return call(run.id(), step, true, path, reference, type);
        }
        var input = new QueryContextInputDTO<>(
                invocation(revision, seconds, path),
                question,
                memory,
                clarification,
                originalQuestion,
                memberCount,
                prior,
                run.workflowVersion());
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
            Intent scopeIntent) {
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
                scopeIntent,
                null,
                Plan.class);
    }

    /**
     * 三种复核共享的实际编译事实。候选排除与意图只在语义复核时单独传递。
     *
     * @param question 已核实日期和回指的本轮问题
     * @param evidence 被选中的同版依据
     * @param rules 当前生效的输出限制
     * @param plan 绑定条件后的实际计划
     * @param memory 已核权的会话上下文
     */
    record Review(
            String question,
            List<QueryEvidenceSnippetDTO> evidence,
            List<OutputRuleVO> rules,
            Plan plan,
            Memory memory) {}

    /**
     * 首次审核和格式重试复用原始输入，只有步骤、修订与时限由各节点决定。
     */
    String check(
            Run run,
            String kind,
            long revision,
            int seconds,
            Review review,
            QueryProtocol.SelectionReview selection,
            Intent intent) {
        return step(
                        run,
                        kind,
                        revision,
                        seconds,
                        review.question(),
                        review.evidence(),
                        review.rules(),
                        review.plan(),
                        review.memory(),
                        intent,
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
        var resolved = intent == null ? null : intent.resolvesClarification();
        var reference = new QueryModelInputDTO<>(
                models.revisionReference(revision),
                question,
                evidence,
                ruleText,
                plan,
                memory,
                terms,
                selection,
                goal,
                resolved,
                intent == null ? null : intent.changes());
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
                goal,
                resolved,
                intent == null ? null : intent.changes());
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
                    "MODEL_QUOTA",
                    "MODEL_FORMAT",
                    "MODEL_RESULT_UNKNOWN",
                    "MODEL_SEMANTIC_RESPONSE_INVALID",
                    "QUERY_PLAN_INVALID",
                    "QUERY_BINDING_CONFLICT",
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
        var bytes = worker.getObject()
                .mutate()
                .requestFactory(
                        HISTORY_PATH.equals(path)
                                        || RERANK_PATH.equals(path)
                                        || "/series-summary".equals(path)
                                        || "/request-review".equals(path)
                                ? optionalFactory
                                : factory)
                .build()
                .post()
                .uri("/internal/v1/query" + path)
                .header("X-Query-Id", id)
                .header("X-Query-Step", step)
                .header("X-Query-Lookup", Boolean.toString(lookup))
                .body(input)
                .retrieve()
                .body(byte[].class);
        if (bytes == null || bytes.length == 0) {
            // 空回包缺少节点结果，仍可尝试读原回执。
            throw new RestClientException("问数节点回包为空");
        }
        try {
            // 解析失败保留协议错误归属，不把响应原文写入日志或重新发起模型调用。
            var result = RESPONSES.readValue(bytes, type);
            if (result != null) {
                return result;
            }
        } catch (JacksonException invalid) {
            throw QueryFailure.step(phase(path), "QUERY_PROTOCOL_INVALID");
        }
        throw QueryFailure.step(phase(path), "QUERY_PROTOCOL_INVALID");
    }
}
