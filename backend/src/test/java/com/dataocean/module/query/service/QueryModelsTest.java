package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.model.service.ModelInvocation;
import com.dataocean.module.model.service.ModelRegistry;
import com.dataocean.module.model.service.ModelRegistry.RevisionReference;
import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO;
import com.dataocean.module.query.mapper.QueryAiStepMapper;
import com.dataocean.module.query.service.QueryModels.Run;
import com.dataocean.module.query.service.QueryProtocol.Index;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.Plan;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 通过真实 RestClient 协议核对数据源准入、节点身份、恢复手势和错误分类。
 */
class QueryModelsTest {

    /**
     * 只有明确许可才能进入后续流程，错误的响应和缺少判定均须阻断。
     */
    @Test
    void requestReviewFailsClosed() {
        var allow = client((request, bytes, execution) -> {
            assertThat(request.getURI().getPath()).endsWith("/request-review");
            return response(HttpStatus.OK, "{\"decision\":\"ALLOW\"}");
        });
        allow.checkRequest("q", "测试", List.of("PROCUREMENT"));
        for (var body : List.of("{}", "{\"decision\":\"DENY\"}", "{\"decision\":\"ALLOW\",\"sql\":\"extra\"}")) {
            var deny = client((request, bytes, execution) -> response(HttpStatus.OK, body));
            assertThatThrownBy(() -> deny.checkRequest("q", "测试", List.of("PROCUREMENT")))
                    .isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 受限字段走纯计算原问核验，不向模型提供内部规则和治理说明。
     */
    @Test
    void fieldReviewSendsOnlyNamesAndRequiresExplicitPermission() {
        var deny = client((request, bytes, execution) -> {
            // 只送核权所需的名称及标记，不能带入内部编号或查询计划。
            assertThat(request.getURI().getPath()).endsWith("/request-review");
            assertThat(new String(bytes, StandardCharsets.UTF_8))
                    .contains("\"policies\":[]", "\"columns\":[", "\"restricted\":true", "线路编号")
                    .doesNotContain("revisionId", "plan", "model");
            return response(HttpStatus.OK, "{\"decision\":\"DENY\"}");
        });
        var fields = List.of(new QueryCorpus.OutputColumn("route", "线路编号", "", true));
        assertThatThrownBy(() -> deny.checkRequest("q", "列出线路编号", List.of(), fields))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("PERMISSION_DENIED");
    }

    /**
     * 显式引用可越过相邻轮次，但不能从摘要或其它会话自行恢复原始条件。
     */
    @Test
    void onlyCurrentAuthorizedTurnsCanBeReferenced() {
        var first = new QueryProtocol.MemoryTurn("first", null, null, null);
        var recent = new QueryProtocol.MemoryTurn("last", null, null, null);
        var older = new QueryProtocol.MemoryTurn("summary", null, null, null);
        var memory = new Memory(null, List.of(first, recent), List.of(older));

        assertThat(memory.requireRecent("first")).isSameAs(first);
        assertThatThrownBy(() -> memory.requireRecent("summary")).isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> memory.requireRecent("unknown")).isInstanceOf(QueryFailure.class);
    }

    /**
     * 当前节点分配与外发登记由测试明确给出。
     */
    private final ModelRegistry registry = mock(ModelRegistry.class);

    /**
     * 模拟模型步骤的登记、状态和历史回执。
     */
    private final QueryAiStepMapper steps = mock(QueryAiStepMapper.class);

    /**
     * 固定请求与执行代次，区分同一轮次的调用。
     */
    private final Run run = new Run("query-a", 3, 0);

    /**
     * 使用固定参考时间和空历史隔离本轮模型输入。
     */
    private final Memory memory = new Memory("2026-11-22T00:00:00Z", List.of(), List.of());

    /**
     * 确定性快照说明无需取得或重放模型额度，异常正文不能交付。
     */
    @Test
    void validatesSummaryResponsesAndNeverFallsBackToGeneration() {
        var input = new QueryModels.SeriesInput("date", "2026-01-01", "2026-01-02", "产量", "件", List.of());
        for (var invalid : List.of(" ", "长".repeat(1001))) {
            var models =
                    client((request, bytes, execution) -> response(HttpStatus.OK, "{\"text\":\"" + invalid + "\"}"));
            assertThatThrownBy(() -> models.summarizeSeries("query-a", input)).isInstanceOf(QueryFailure.class);
        }
        var models = client((request, bytes, execution) -> {
            assertThat(request.getURI().getPath()).endsWith("/series-summary");
            return response(HttpStatus.OK, "{\"text\":\"统计结果\"}");
        });
        assertThat(models.summarizeSeries("query-a", input)).isEqualTo("统计结果");
        assertThat(client((r, b, e) -> response(HttpStatus.OK, "{\"text\":null}"))
                        .summarizeSeries("query-a", input))
                .isNull();
        var unavailable = client((r, b, e) -> response(HttpStatus.BAD_GATEWAY, "{}"));
        unavailable.checkRequest("query-a", "问题", List.of());
        assertThatThrownBy(() -> unavailable.summarizeSeries("query-a", input)).isInstanceOf(QueryFailure.class);
        verify(registry, never()).invocation(anyLong(), anyInt());
    }

    /**
     * 预检和无副作用观察的许可相互独立。已派发的观察只读取相同台账。
     */
    @Test
    void observesOnlyPermittedDispatchAndReplay() {
        when(steps.issue("query-a", 3, "flow-open")).thenReturn(1, 0);
        when(steps.canLookup("query-a", 3, "flow-open")).thenReturn(true);
        var replay = new AtomicBoolean();
        var models = client((r, b, e) -> {
            assertThat(r.getHeaders().getFirst("X-Query-Lookup")).isEqualTo(Boolean.toString(replay.getAndSet(true)));
            return response(HttpStatus.OK, "{\"stage\":\"OPEN\",\"action\":\"UNDERSTAND\"}");
        });
        var flow = new QueryDispatch(models, new Run("query-a", 3, 0, QueryProtocol.CURRENT_WORKFLOW));
        assertThat(flow.active()).isTrue();
        assertThat(flow.next(QueryDispatch.Stage.OPEN, Set.of(QueryDispatch.Action.UNDERSTAND), "EARLIER", null))
                .isEqualTo(QueryDispatch.Action.UNDERSTAND);
        assertThatThrownBy(() -> flow.next(QueryDispatch.Stage.OPEN, Set.of(QueryDispatch.Action.RECALL)))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 恢复时区分暂缺回执与输入冲突，空内容不视作成功。
     */
    @ParameterizedTest
    @ValueSource(strings = {"QUERY_CHECKPOINT_UNAVAILABLE", "QUERY_STEP_OUTCOME_UNKNOWN", "QUERY_STEP_CONFLICT", ""})
    void keepsRecoveryDistinctFromChangedInput(String detail) {
        when(steps.canLookup("query-a", 3, "semantic")).thenReturn(true);
        var models = client((request, bytes, execution) -> detail.isEmpty()
                ? response(HttpStatus.OK, "")
                : response(HttpStatus.CONFLICT, "{\"detail\":\"" + detail + "\"}"));
        assertThatThrownBy(() -> models.check(
                        run,
                        "semantic",
                        31,
                        10,
                        new QueryModels.Review("库存", List.of(), List.of(), null, memory),
                        null,
                        null))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> {
                    // 输入冲突须终止并保留复核阶段，未决回执仍允许恢复。
                    if ("QUERY_STEP_CONFLICT".equals(detail)) {
                        assertThat(failure.phase()).isEqualTo("CHECKING");
                        assertThat(failure.diagnostic()).isEqualTo("QUERY_STEP_INPUT_CHANGED");
                    } else {
                        assertThat(failure).hasMessage("RECOVERY_PENDING");
                    }
                });
    }

    /**
     * 两个索引复用同一修订，首次发出完整配置，回读只携带固定身份。
     */
    @Test
    void freezesEmbeddingIdentityAcrossReceiptLookup() {
        var embedding = new RevisionReference("41", "OPENAI_EMBEDDINGS", "https://provider.invalid", "sample");
        var indexes = List.of(
                new Index<>("6", "7", "8", "digest", "fixture-a", List.of(), embedding),
                new Index<>("9", "10", "11", "second", "fixture-b", List.of(), embedding));
        when(steps.issue("query-a", 3, "retrieve")).thenReturn(1, 0);
        when(steps.canLookup("query-a", 3, "retrieve")).thenReturn(true);
        when(registry.invocation(41L, 16))
                .thenReturn(new ModelInvocation(
                        "41", "OPENAI_EMBEDDINGS", "https://provider.invalid", "sample", 16, "synthetic-value"));
        var payloads = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            payloads.add(new String(bytes, StandardCharsets.UTF_8));
            return response(HttpStatus.OK, "[]");
        });
        assertThat(models.retrieve(run, "能耗", indexes, 23)).isEmpty();
        assertThat(models.retrieve(run, "能耗", indexes, 23)).isEmpty();
        assertThat(payloads.get(0)).contains("fixture-a", "fixture-b", "synthetic-value");
        assertThat(payloads.get(1)).contains("fixture-a", "fixture-b", "41").doesNotContain("synthetic-value");
        verify(registry).invocation(41L, 16);
    }

    /**
     * 缺失客户端时禁止执行模型节点。
     */
    @Test
    void rejectsMissingWorkerBeforeDispatch() {
        var clients = new StaticListableBeanFactory().getBeanProvider(RestClient.class);
        assertThatThrownBy(new QueryModels(clients, registry, steps)::requireWorker)
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 只有状态和载荷一致的绑定回包才能交给工作者。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "null",
                "{}",
                "{\"action\":\"READY\",\"retain\":false,\"conditions\":[]}",
                "{\"action\":\"WAIT\",\"retain\":false,\"conditions\":[]}",
                "{\"action\":\"WAIT\",\"retain\":false,\"conditions\":[],\"prompt\":\" \"}",
                "{\"action\":\"GAP\",\"conditions\":[],\"retain\":true}",
                "{\"action\":\"GAP\",\"retain\":false,\"conditions\":[],\"previousId\":\"other\"}",
                "{\"action\":\"GAP\",\"retain\":false,\"conditions\":[],\"prompt\":\"extra\"}",
                "{\"action\":\"PLAN\",\"retain\":false,\"conditions\":[],\"plan\":{}}",
                "{\"action\":\"GAP\",\"conditions\":[{}]}",
                "{\"action\":\"GAP\",\"retain\":false}"
            })
    void rejectsInconsistentBindingPayloads(String body) {
        when(steps.issue("query-a", 3, "route")).thenReturn(1);
        var models = client((r, b, e) -> response(HttpStatus.OK, body));
        assertThatThrownBy(() -> models.resolve(run, "route", null, null, List.of(), List.of(), null, null))
                .isInstanceOfSatisfying(
                        QueryFailure.class, f -> assertThat(f.diagnostic()).isEqualTo("QUERY_PROTOCOL_INVALID"));
    }

    /**
     * 核对授权片段的顺序和绑定关系，不能将不同数量的目录传给执行端。
     */
    @Test
    void forwardsAlignedEvidenceWithoutInventingValueDomains() {
        var snippet = new QueryEvidenceSnippetDTO("1", "说明", Map.of(), List.of());
        var basis = mock(QueryCorpus.Basis.class);
        when(basis.snippet()).thenReturn(snippet);
        var intent = new QueryProtocol.Intent("用量", List.of(), false, null, null);
        var models = client((r, b, e) -> {
            if (r.getURI().getPath().endsWith("/priority")) {
                return response(HttpStatus.OK, "{\"order\":[1,0]}");
            }
            assertThat(new String(b, StandardCharsets.UTF_8)).contains("说明");
            return response(
                    HttpStatus.OK, "{\"action\":\"WAIT\",\"prompt\":\"选哪一个区域？\",\"retain\":false,\"conditions\":[]}");
        });
        when(steps.issue("query-a", 3, "route")).thenReturn(1);
        when(steps.issue("query-a", 3, "priority")).thenReturn(1);
        assertThat(models.bindScope(run, "用量", intent, List.of(basis))).isSameAs(intent);
        assertThat(models.prioritize(run, intent, List.of(basis, basis)).order())
                .containsExactly(1, 0);
        assertThatThrownBy(() -> models.resolve(run, "route", null, null, List.of(basis), List.of(), intent, null))
                .isInstanceOf(QueryFailure.class);
        assertThat(models.resolve(run, "route", null, null, List.of(basis), List.of(snippet), intent, null)
                        .action())
                .isEqualTo(QueryModels.Next.WAIT);
    }

    /**
     * 机器协议拒绝任意 SQL、重复决定、尾随内容和字符串序号。
     */
    @Test
    void rejectsNonCanonicalAnswers() {
        when(steps.issue("query-a", 3, "plan")).thenReturn(1);
        for (var body : List.of(
                "{\"decision\":\"READY\",\"sql\":\"forbidden\"}",
                "{\"decision\":\"READY\",\"decision\":\"DENIED\"}",
                "{\"decision\":\"READY\"} {}",
                "{\"decision\":\"KNOWLEDGE\",\"section\":\"0\"}")) {
            // 仅检查受控诊断，无效内容不得回显。
            var models = client((request, bytes, execution) -> response(HttpStatus.OK, body));
            assertThatThrownBy(() -> models.plan(run, 31, 10, "定义", List.of(), List.of(), memory, null))
                    .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.diagnostic())
                            .isEqualTo("QUERY_PROTOCOL_INVALID"));
        }
    }

    /**
     * 新协议明确回答方式和计算请求，不允许从重写后的检索表达猜测。
     */
    @Test
    void readsTypedOperationAndMode() {
        when(steps.issue("query-a", 3, "intent")).thenReturn(1);
        var models = client((request, bytes, execution) -> {
            assertThat(new String(bytes, StandardCharsets.UTF_8)).contains("\"workflowVersion\":2");
            return response(
                    HttpStatus.OK,
                    """
                    {"retrievalQuery":"生产量","conditions":[],"ambiguous":false,
                     "goal":{"answer":{"mode":"MIXED","calculations":["AVERAGE"]}}}
                    """);
        });
        var intent = models.understand(new Run("query-a", 3, 0, 2), 31, 10, "单台产量和它的计算依据", memory);
        assertThat(intent.goal().answer().mode()).isEqualTo(QueryProtocol.AnswerMode.MIXED);
        assertThat(intent.goal().answer().calculations()).containsExactly(QueryCalculation.AVERAGE);
    }

    /**
     * 真实 Jackson 读取日期，拒绝错误时钟和跨月冒充整月。
     */
    @Test
    void checksCalendarEvidence() {
        when(steps.issue("query-a", 3, "frame")).thenReturn(1);
        var models = client(
                (request, bytes, execution) -> response(
                        HttpStatus.OK,
                        """
                {"calendar":{"anchor":"2026-11-22","kind":"MONTH","start":"2026-10-01","end":"2026-10-31",
                 "daily":false,"total":true,"needsMonth":false,"restated":false},
                "history":{"kind":"NEW","search":"合计","continuation":false},"targets":[],"earlier":[],"action":"UNDERSTAND"}
                """));
        var day = LocalDate.parse("2026-11-22");
        var result = models.frame(run, new QueryModels.FrameInput("上月合计", null, null, memory))
                .calendar();
        assertThat(result.verify(day).start().toString()).isEqualTo("2026-10-01");
        assertThatThrownBy(() -> result.verify(day.plusDays(1))).isInstanceOf(QueryFailure.class);
        var wrong = new QueryCalendar(day, QueryCalendar.Kind.MONTH, day, day, false, false, false, false, null);
        assertThatThrownBy(() -> wrong.verify(day)).isInstanceOf(QueryFailure.class);
    }

    /**
     * 完整时间片段作为类型化 Python 回执读取，平台按既定动作停止。
     */
    @Test
    void readsUnresolvedTimeIntent() {
        when(steps.issue("query-a", 3, "frame")).thenReturn(1);
        var models = client(
                (request, bytes, execution) -> response(
                        HttpStatus.OK,
                        """
                {"calendar":{"anchor":"2026-11-22","kind":"MODEL","start":null,"end":null,
                  "daily":false,"total":false,"needsMonth":false,"restated":false,
                  "timeIntent":{"windows":["2025年3月12日至15日","2025年4月"],"output":"SEPARATE"}},
                 "history":{"kind":"NEW","search":"运费","continuation":false},"targets":[],"earlier":[],"action":"UNSUPPORTED_TIME_WINDOWS"}
                """));
        var result = models.frame(run, new QueryModels.FrameInput("分别统计运费", null, null, memory));
        var calendar = result.calendar().verify(LocalDate.parse("2026-11-22"));
        assertThat(calendar.timeIntent().windows()).containsExactly("2025年3月12日至15日", "2025年4月");
        assertThat(result.action()).isEqualTo(QueryDispatch.Action.UNSUPPORTED_TIME_WINDOWS);
    }

    /**
     * 禁止以其它会话的轮次或任意偏移替换已核实的上文。
     */
    @Test
    void rejectsForeignHistory() {
        var correct = new QueryHistory("one", QueryHistory.Kind.ADJACENT, null, null, -1, null, true, "能耗");
        assertThat(correct.verify("one", null)).isSameAs(correct);
        var foreign = new QueryHistory("two", QueryHistory.Kind.ADJACENT, null, null, -1, null, true, "能耗");
        var arbitrary = new QueryHistory("one", QueryHistory.Kind.ADJACENT, null, null, 3, null, true, "能耗");
        assertThatThrownBy(() -> foreign.verify("one", null)).isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> arbitrary.verify("one", null)).isInstanceOf(QueryFailure.class);
    }

    /**
     * 提交与检查点回读必须携带同一份目标与用户条件。
     */
    @Test
    void passesTheGroundedGoalToPlanning() {
        when(steps.issue("query-a", 3, "plan")).thenReturn(1, 0);
        when(steps.canLookup("query-a", 3, "plan")).thenReturn(true);
        var models = client((request, bytes, execution) -> {
            // 断言正式机器调用中包含意图目标，检索改写没有取代原话。
            var body = new String(bytes, StandardCharsets.UTF_8);
            assertThat(body)
                    .contains("\"measure\":\"净能耗\"", "\"requestedTerms\":[]")
                    .doesNotContain("改写字样", "\"ranking\"");
            return response(HttpStatus.OK, "{\"decision\":\"NO_KNOWLEDGE\"}");
        });
        var intent = new QueryProtocol.Intent(
                "改写字样",
                List.of(),
                false,
                null,
                null,
                null,
                new QueryProtocol.QueryGoal("净能耗", null, null, null, null, null, null));
        for (int i = 0; i < 2; i++) {
            // 第一次登记并发送，第二次回读已有回执。
            assertThat(models.plan(run, 9, 10, "查询净能耗", List.of(), List.of(), memory, intent)
                            .decision())
                    .isEqualTo("NO_KNOWLEDGE");
        }
    }

    /**
     * 初次绑定、受控修正、语义复核及格式重试共享同一份排行要求。
     */
    @Test
    void keepsRankingThroughRepairAndSemanticReview() {
        var rank = new QueryProtocol.Ranking("ASC", 5);
        var goal = new QueryProtocol.QueryGoal("销量", "商品", null, null, null, rank, null);
        var intent = new QueryProtocol.Intent("检索内容", List.of(), false, null, null, null, goal);
        for (var stage : List.of("plan", "repair-parameter", "semantic", "semantic-retry")) {
            // 首发与回读必须使用相同的键和目标。
            when(steps.issue("query-a", 3, stage)).thenReturn(1, 0);
            when(steps.canLookup("query-a", 3, stage)).thenReturn(true);
        }
        var models = client((request, bytes, execution) -> {
            // 不传入检索改写，校验结构化参数和实际模型路由。
            assertThat(new String(bytes, StandardCharsets.UTF_8))
                    .contains("\"order\":\"ASC\"", "\"limit\":5", "\"dimension\":\"商品\"")
                    .doesNotContain("检索内容");
            var decision = request.getURI().getPath().contains("semantic") ? "ALLOW" : "NO_KNOWLEDGE";
            return response(HttpStatus.OK, "{\"decision\":\"" + decision + "\"}");
        });
        for (int index = 0; index < 2; index++) {
            // 同一轮重放已登记者，不能二次推断方向。
            var q = "按销量由少到多取前五种商品";
            models.plan(run, 9, 10, q, List.of(), List.of(), memory, intent);
            models.repairParameter(run, 9, 10, q, List.of(), List.of(), null, memory, intent);
            assertThat(models.check(
                            run,
                            "semantic",
                            11,
                            10,
                            new QueryModels.Review(q, List.of(), List.of(), null, memory),
                            null,
                            intent))
                    .isEqualTo("ALLOW");
            assertThat(models.check(
                            run,
                            "semantic-retry",
                            11,
                            12,
                            new QueryModels.Review(q, List.of(), List.of(), null, memory),
                            null,
                            intent))
                    .isEqualTo("ALLOW");
        }
    }

    /**
     * 补充必须带着原问和实际澄清，才允许更新原来的歧义结论。
     */
    @Test
    void acceptsResolutionOnlyWithAnOriginalQuestion() {
        when(steps.issue("query-a", 3, "supplement-scope")).thenReturn(1);
        var models = client(
                (request, bytes, execution) -> response(
                        HttpStatus.OK,
                        """
                {"retrievalQuery":"净能耗","goal":{"measure":"净能耗"},"conditions":[],"resolvesClarification":true}
                """));
        assertThatThrownBy(() -> models.understandSupplement(run, 31, 10, "净能耗", memory, "哪种能耗？", null, null, null))
                .isInstanceOf(QueryFailure.class);
        var complete = models.understandSupplement(run, 31, 10, "净能耗", memory, "哪种能耗？", "统计能耗", null, null);
        assertThat(complete.resolvesClarification()).isTrue();
        assertThat(complete.goal().measure()).isEqualTo("净能耗");
    }

    /**
     * 每个上传阶段交换自己的编译后协议，且没有部署准入的业务数据不外发。
     */
    @Test
    void dispatchesDifferentContractsAndHonorsScope() {
        var seen = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            var path = request.getURI().getPath();
            seen.add(request.getHeaders().getFirst("X-Query-Step") + ":"
                    + request.getHeaders().getFirst("X-Query-Lookup"));
            if (path.endsWith("/retrieve")) {
                return response(HttpStatus.OK, "[{\"binding\":\"6\",\"ordinal\":0,\"digest\":\"abc\"}]");
            }
            if (path.endsWith("/plan") || path.endsWith("/repair-parameter")) {
                return response(HttpStatus.OK, "{\"decision\":\"READY\",\"filters\":[],\"fields\":[]}");
            }
            if (path.endsWith("/explanation")) {
                // 说明节点只接收可披露范围和可信事实，返回引用。
                assertThat(new String(bytes, StandardCharsets.UTF_8))
                        .contains("\"scope\":\"末轮范围\"", "\"facts\":[\"妥投量为 4 件。\"]")
                        .doesNotContain("\"question\"", "\"result\"");
                return response(HttpStatus.OK, "{\"factIds\":[1]}");
            }
            return response(HttpStatus.OK, "{\"decision\":\"ALLOW\"}");
        });
        when(steps.issue("query-a", 3, "plan")).thenReturn(1);
        when(steps.issueExplanation("query-a", 2, "explanation-2")).thenReturn(1);
        when(steps.canLookup("query-a", 3, "retrieve")).thenReturn(true);
        when(steps.canLookup("query-a", 3, "repair-parameter-clarified")).thenReturn(true);
        when(steps.canLookup("query-a", 3, "semantic")).thenReturn(true);
        models.requireWorker();
        assertThat(models.retrieve(run, "净能耗", List.of(), 10).get(0).binding()).isEqualTo("6");
        Plan plan = models.plan(run, 9, 35, "净能耗", List.of(), List.of(), memory, null);
        assertThat(plan.decision()).isEqualTo("READY");
        assertThat(models.repairParameter(
                                new Run("query-a", 3, 1), 9, 10, "净能耗", List.of(), List.of(), plan, memory, null)
                        .decision())
                .isEqualTo("READY");
        assertThat(models.check(
                        run,
                        "semantic",
                        11,
                        12,
                        new QueryModels.Review("净能耗", List.of(), List.of(), plan, memory),
                        null,
                        null))
                .isEqualTo("ALLOW");
        assertThat(models.explain("query-a", 2, 11, 8, "末轮范围", List.of("妥投量为 4 件。")))
                .containsExactly(1);
        assertThat(seen)
                .containsExactly(
                        "retrieve:true",
                        "plan:false",
                        "repair-parameter-clarified:true",
                        "semantic:true",
                        "explanation-2:false");
    }

    /**
     * 原轮的额外复核只登记一次，接管者按原修订和原证据读取同一回执。
     */
    @Test
    void semanticRetryHasAnIndependentResumableReceipt() {
        var key = "semantic-retry";
        var resumed = new Run("query-a", 4, 0);
        when(steps.issue("query-a", 3, key)).thenReturn(1);
        when(steps.canLookup("query-a", 4, key)).thenReturn(true);
        var lookups = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            // 同一请求的额外复核使用独立步骤，两次读取保持原问题。
            assertThat(request.getURI().getPath()).endsWith("/model/semantic-retry");
            assertThat(request.getHeaders().getFirst("X-Query-Step")).isEqualTo(key);
            var lookup = request.getHeaders().getFirst("X-Query-Lookup");
            lookups.add(lookup);
            var body = new String(bytes, StandardCharsets.UTF_8);
            assertThat(body).contains("净能耗");
            if ("true".equals(lookup)) {
                // 已登记的回执不重新取得外发凭据。
                assertThat(body).doesNotContain("apiKey");
            }
            return response(HttpStatus.OK, "{\"decision\":\"DENY\"}");
        });
        assertThat(models.check(
                        run,
                        "semantic-retry",
                        11,
                        12,
                        new QueryModels.Review("净能耗", List.of(), List.of(), null, memory),
                        null,
                        null))
                .isEqualTo("DENY");
        assertThat(models.check(
                        resumed,
                        "semantic-retry",
                        11,
                        12,
                        new QueryModels.Review("净能耗", List.of(), List.of(), null, memory),
                        null,
                        null))
                .isEqualTo("DENY");
        assertThat(lookups).containsExactly("false", "true");
        verify(registry).invocation(11L, 12);
    }

    /**
     * 首发明确未开始时归还登记，接管后的同一轮可用原节点重新申请。
     */
    @Test
    void defersConfirmedUnstartedStepUntilItCanBeDispatchedAgain() {
        var resumed = new Run("query-a", 4, 0);
        when(steps.issue("query-a", 3, "intent")).thenReturn(1);
        when(steps.issue("query-a", 4, "intent")).thenReturn(1);
        var lookups = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            // Python 在发出登记命令之前拒绝，后续代次仍使用同一节点。
            lookups.add(request.getHeaders().getFirst("X-Query-Lookup"));
            assertThat(request.getHeaders().getFirst("X-Query-Step")).isEqualTo("intent");
            return lookups.size() == 1
                    ? response(HttpStatus.SERVICE_UNAVAILABLE, "{\"detail\":\"QUERY_CHECKPOINT_NOT_STARTED\"}")
                    : response(HttpStatus.OK, "{\"retrievalQuery\":\"库存\"}");
        });
        assertThatThrownBy(() -> models.understand(run, 31, 12, "库存", memory))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RECOVERY_PENDING");
        verify(steps).releaseUnstarted("query-a", 3, "intent");
        assertThat(models.understand(resumed, 31, 12, "库存", memory).retrievalQuery())
                .isEqualTo("库存");
        assertThat(lookups).containsExactly("false", "false");
    }

    /**
     * 普通依赖错误仍核对原回执，派发状态不明时不回收登记。
     */
    @Test
    void doesNotReleaseDispatchWhenCheckpointOutcomeIsUnknown() {
        when(steps.issue("query-a", 3, "intent")).thenReturn(1);
        var lookups = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            // 模拟原调用已尝试登记但其结果不明，两次服务响应均不可确认。
            lookups.add(request.getHeaders().getFirst("X-Query-Lookup"));
            return response(HttpStatus.SERVICE_UNAVAILABLE, "{\"detail\":\"QUERY_CHECKPOINT_UNAVAILABLE\"}");
        });
        assertThatThrownBy(() -> models.understand(run, 31, 12, "库存", memory))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RECOVERY_PENDING");
        assertThat(lookups).containsExactly("false", "true");
        verify(steps, never()).releaseUnstarted("query-a", 3, "intent");
    }

    /**
     * 旧代次失去租约时不能对尚未登记的步骤回读，新代次仍可正常首发。
     */
    @Test
    void expiredGenerationCannotReserveAnUnissuedStepInRedis() {
        var owner = new Run("query-a", 4, 0);
        when(steps.issue("query-a", 4, "retrieve")).thenReturn(1);
        var calls = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            // Redis 回读可能占位，因此只允许拿到登记资格的代次发出请求。
            calls.add(request.getHeaders().getFirst("X-Query-Lookup"));
            return response(HttpStatus.OK, "[]");
        });

        assertThatThrownBy(() -> models.retrieve(run, "净能耗", List.of(), 10))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RECOVERY_PENDING");
        assertThat(models.retrieve(owner, "净能耗", List.of(), 10)).isEmpty();
        assertThat(calls).containsExactly("false");
    }

    /**
     * 解释修订失去租约时也不能新建 Redis 回读身份。
     */
    @Test
    void expiredExplanationDoesNotReserveAReceipt() {
        var models = client((request, bytes, execution) -> {
            // 失去资格的解释不能访问 Python。
            throw new AssertionError("无权回读解释修订");
        });

        assertThatThrownBy(() -> models.explain("query-a", 2, 31L, 8, "末轮范围", List.of("妥投量为 4 件。")))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RECOVERY_PENDING");
        verify(registry, never()).invocation(anyLong(), anyInt());
    }

    /**
     * 问题理解以独立的阶段和模型修订派发，恢复时读取原回执。
     */
    @Test
    void dispatchesAndRecoversIntent() {
        when(registry.invocation(31L, 28))
                .thenReturn(new ModelInvocation(
                        "31", "OPENAI_CHAT_COMPLETIONS", "https://provider.invalid", "sample", 28, "fixture"))
                .thenThrow(BizIllegalException.state("当前模型已停用"));
        when(registry.revisionReference(31L))
                .thenReturn(
                        new RevisionReference("31", "OPENAI_CHAT_COMPLETIONS", "https://provider.invalid", "sample"));
        when(steps.issue("query-a", 3, "intent")).thenReturn(1, 0);
        when(steps.canLookup("query-a", 3, "intent")).thenReturn(true);
        var seen = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            assertThat(request.getURI().getPath()).endsWith("/intent");
            assertThat(request.getHeaders().getFirst("X-Query-Step")).isEqualTo("intent");
            var body = new String(bytes, StandardCharsets.UTF_8);
            assertThat(body).contains("\"revisionId\":\"31\"");
            var lookup = request.getHeaders().getFirst("X-Query-Lookup");
            seen.add(lookup);
            if ("false".equals(lookup)) {
                // 首次断连后，实际发送给回读接口的身份不含原凭据。
                assertThat(body).contains("\"apiKey\"");
                throw new ResourceAccessException("lost intent reply");
            }
            assertThat(body).doesNotContain("\"apiKey\"", "\"timeoutSeconds\"");
            return response(HttpStatus.OK, "{\"retrievalQuery\":\"按线路查询物流状态\"}");
        });

        assertThat(models.understand(run, 31, 60, "物流状态", memory).retrievalQuery())
                .isEqualTo("按线路查询物流状态");
        assertThat(models.understand(run, 31, 60, "物流状态", memory).retrievalQuery())
                .isEqualTo("按线路查询物流状态");
        assertThat(seen).containsExactly("false", "true", "true");
        verify(registry).invocation(31L, 28);
    }

    /**
     * 继续查回原排序和澄清回执时，不能重复发送凭据或混用问题理解的阶段。
     */
    @Test
    void distinguishesRerankAndSupplementReceipts() {
        when(registry.invocation(31L, 9))
                .thenReturn(
                        new ModelInvocation("31", "COHERE_RERANK", "https://provider.invalid", "sample", 9, "fixture"));
        when(registry.revisionReference(31L))
                .thenReturn(new RevisionReference("31", "COHERE_RERANK", "https://provider.invalid", "sample"));
        when(steps.issue("query-a", 3, "rag-rerank")).thenReturn(1, 0);
        when(steps.canLookup("query-a", 3, "rag-rerank")).thenReturn(true);
        when(steps.canLookup("query-a", 3, "supplement-scope")).thenReturn(true);
        var seen = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            // 验证真实内部请求使用独立的步骤标识和正确的回读标志。
            var step = request.getHeaders().getFirst("X-Query-Step");
            var lookup = request.getHeaders().getFirst("X-Query-Lookup");
            seen.add(step + ":" + lookup);
            var body = new String(bytes, StandardCharsets.UTF_8);
            if ("true".equals(lookup)) {
                // 回执查询只带固定身份和原确认输入。
                assertThat(body).doesNotContain("apiKey");
            }
            if ("rag-rerank".equals(step)) {
                // 重排只能返回原候选已登记的顺序。
                return response(HttpStatus.OK, "{\"order\":[1,0]}");
            }
            return response(HttpStatus.OK, "{\"retrievalQuery\":\"   \"}");
        });

        assertThat(models.rerank(run, 31, 26, "路线", List.of("甲", "乙")).order()).containsExactly(1, 0);
        assertThat(models.rerank(run, 31, 6, "路线", List.of("甲", "乙")).order()).containsExactly(1, 0);
        assertThatThrownBy(() -> models.understandSupplement(run, 31, 9, "华东区", memory, null, null, null, null))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("TECHNICAL_FAILURE");
        assertThat(seen).containsExactly("rag-rerank:false", "rag-rerank:true", "supplement-scope:true");
    }

    /**
     * 首次提问检查必需节点，缺少可选节点时按既定规则回退。
     */
    @Test
    void checksRequiredAndOptionalNodesBeforeDispatch() {
        var models = client((request, bytes, execution) -> {
            // 前置检查只读取模型配置。
            throw new AssertionError("前置检查不得发起模型调用");
        });
        when(registry.requireBinding("intent")).thenReturn(31L);
        when(registry.requireBinding("sql-semantic-check")).thenReturn(31L);
        models.requireReady(false);
        verify(registry).verifyActive(31L);
        verify(registry).requireBinding("intent");
        when(registry.requireBinding("intent")).thenThrow(BizIllegalException.state("未配置"));
        assertThatThrownBy(() -> models.requireReady(false))
                .isInstanceOfSatisfying(BizIllegalException.class, error -> {
                    // 问题理解节点缺失使用独立的业务码。
                    assertThat(error.getCode()).isEqualTo(ErrorCode.QUERY_INTENT_UNAVAILABLE.getCode());
                });
        assertThatThrownBy(() -> models.revision("intent")).isInstanceOf(QueryFailure.class);
        assertThat(models.historySummaryRevision()).isZero();
        assertThat(models.rerankRevision()).isZero();
    }

    /**
     * 缺少生成节点不影响基础取数的提交资格。
     */
    @Test
    void admitsDirectQueriesWithoutGeneration() {
        when(registry.requireBinding("intent")).thenReturn(31L);
        when(registry.requireBinding("sql-generate")).thenThrow(BizIllegalException.state("未配置"));
        var models = client((request, bytes, execution) -> {
            // 提交资格只核对当前配置。
            throw new AssertionError("资格核验不得外发模型");
        });

        when(registry.requireBinding("sql-semantic-check")).thenReturn(31L);
        models.requireReady(false);
        var input = models.initialInput("scope", memory, List.of(6L), true);
        assertThat(input.workflowVersion()).isEqualTo(7);
        assertThat(input.generationRevision()).isZero();
        assertThat(input.repairRevision()).isNull();
        assertThat(input.intentRevision()).isEqualTo(31L);
        assertThat(input.semanticRevision()).isEqualTo(31L);
        for (var node : List.of("sql-generate", "sql-repair")) {
            // 提交和首次冻结均不能访问旧节点。
            verify(registry, never()).requireBinding(node);
            verify(registry, never()).activeBinding(node);
        }
    }

    /**
     * 只有存在输出规则的来源需要提前检查结果含义复核。
     */
    @Test
    void checksOutputMeaningOnlyForRestrictedQueries() {
        when(registry.requireBinding("intent")).thenReturn(30L);
        when(registry.requireBinding("sql-semantic-check")).thenReturn(30L);
        when(registry.requireBinding("output-meaning")).thenThrow(BizIllegalException.state("未配置"));
        var models = client((request, bytes, execution) -> {
            // 配置检查无需外发问题。
            throw new AssertionError("配置检查不可调用模型");
        });

        models.requireReady(false);
        verify(registry, never()).requireBinding("output-meaning");
        assertThatThrownBy(() -> models.requireReady(true)).isInstanceOfSatisfying(BizIllegalException.class, error -> {
            // 受规则约束的来源收到专用业务码。
            assertThat(error.getCode()).isEqualTo(ErrorCode.QUERY_REQUIRED_NODE_UNAVAILABLE.getCode());
            assertThat(error.getMessage()).contains("输出含义识别");
        });
        when(registry.requireBinding("sql-semantic-check")).thenThrow(BizIllegalException.state("已停用"));
        assertThatThrownBy(() -> models.requireReady(false)).hasMessageContaining("SQL 意图语义核对");
    }

    /**
     * 来源选项与实际提交对同一节点缺失给出一致结果，两种授权范围都不得为配置检查调用模型。
     */
    @ParameterizedTest
    @CsvSource({
        "sql-generate,false,false",
        "sql-generate,true,false",
        "sql-semantic-check,false,true",
        "sql-semantic-check,true,true",
        "output-meaning,false,false",
        "output-meaning,true,true"
    })
    void sourceAvailabilityMatchesAdmission(String missing, boolean restricted, boolean blocked) {
        var models = client((request, bytes, execution) -> {
            throw new AssertionError("检查来源模型是否就绪不应外发用户输入");
        });
        for (String node : List.of("intent", "sql-generate", "sql-semantic-check", "output-meaning")) {
            // 同一模型可以供多个节点使用，但缺失节点需按各自的协议检查。
            if (missing.equals(node)) {
                when(registry.requireBinding(node)).thenThrow(BizIllegalException.state("验收未分配"));
            } else {
                when(registry.requireBinding(node)).thenReturn(31L);
            }
        }
        var option = models.readiness(true).block(restricted);
        if (blocked) {
            assertThat(option).isNotNull();
            assertThatThrownBy(() -> models.requireReady(restricted))
                    .isInstanceOfSatisfying(BizIllegalException.class, failure -> {
                        assertThat(failure.getCode()).isEqualTo(option.code().getCode());
                        assertThat(failure.getMessage()).isEqualTo(option.reason());
                    });
        } else {
            assertThat(option).isNull();
            models.requireReady(false);
        }
    }

    /**
     * 已落盘的限流回执按原节点和受控原因结算。
     */
    @Test
    void preservesRateLimitFromModelReceipt() {
        when(steps.issue("query-a", 3, "plan")).thenReturn(1);
        var models = client((request, bytes, execution) ->
                response(HttpStatus.FAILED_DEPENDENCY, "{\"detail\":\"MODEL_RATE_LIMIT\"}"));
        assertThatThrownBy(() -> models.plan(run, 31, 10, "库存", List.of(), List.of(), memory, null))
                .isInstanceOfSatisfying(QueryFailure.class, error -> {
                    // 诊断应保留限流类别和原规划阶段。
                    assertThat(error.diagnostic()).isEqualTo("MODEL_RATE_LIMIT");
                    assertThat(error.phase()).isEqualTo("GENERATING");
                });
    }

    /**
     * 内部失败回执只接受精确已知的原因，原始文本或异常结构保持通用失败。
     */
    @ParameterizedTest(name = "{index}：{1}")
    @MethodSource("failureReasons")
    void keepsOnlyRecognizedFailureReasons(String body, String diagnostic) {
        when(steps.issue("query-a", 3, "plan")).thenReturn(1);

        // 通过真实 RestClient 解码，未识别内容不会进入用户诊断。
        var models = client((request, bytes, execution) -> response(HttpStatus.FAILED_DEPENDENCY, body));
        assertThatThrownBy(() -> models.plan(run, 31, 10, "库存", List.of(), List.of(), memory, null))
                .isInstanceOfSatisfying(QueryFailure.class, error -> assertThat(error.diagnostic())
                        .isEqualTo(diagnostic));
    }

    /**
     * 每个原回执样本对应其对外诊断类别。
     */
    static Stream<Arguments> failureReasons() {
        return Stream.of(
                Arguments.of("{\"detail\":\"MODEL_AUTH\"}", "MODEL_AUTH"),
                Arguments.of("{\"detail\":\"MODEL_INVALID_RESPONSE\"}", "MODEL_FORMAT"),
                Arguments.of("{\"detail\":\"MODEL_RESULT_UNKNOWN\"}", "MODEL_RESULT_UNKNOWN"),
                Arguments.of("{\"detail\":\"MODEL_RECORD_UNAVAILABLE\"}", "MODEL_RECORD_UNAVAILABLE"),
                Arguments.of("{\"detail\":\"TIMEOUT\"}", "QUERY_STEP_TIMEOUT"),
                Arguments.of("{\"detail\":\"provider MODEL_AUTH https://private.invalid\"}", "QUERY_STEP_FAILED"),
                Arguments.of("{\"detail\":{\"message\":\"MODEL_RATE_LIMIT\"}}", "QUERY_STEP_FAILED"));
    }

    /**
     * 真正断连只查回执，旧代次失败保留恢复待核实。
     */
    @Test
    void transportErrorUsesLookupWithoutRedispatch() {
        when(steps.issue("query-a", 3, "retrieve")).thenReturn(1);
        var calls = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            String lookup = request.getHeaders().getFirst("X-Query-Lookup");
            calls.add(lookup);
            if ("false".equals(lookup)) {
                throw new ResourceAccessException("lost reply");
            }
            return response(HttpStatus.OK, "[]");
        });
        assertThat(models.retrieve(run, "妥投量", List.of(), 9)).isEmpty();
        assertThat(calls).containsExactly("false", "true");

        var interrupted = client((request, bytes, execution) -> {
            throw new ResourceAccessException("offline");
        });
        assertThatThrownBy(() -> interrupted.retrieve(run, "妥投量", List.of(), 9))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RECOVERY_PENDING");
        when(steps.issue("query-a", 3, "retrieve")).thenReturn(0);
        when(steps.canLookup("query-a", 3, "retrieve")).thenReturn(true);
        assertThatThrownBy(() -> interrupted.retrieve(run, "妥投量", List.of(), 9))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RECOVERY_PENDING");
    }

    /**
     * 传输超时后原节点仍在运行，接管只读原回执并继续。
     */
    @Test
    void resumesWithLateReceiptWithoutResendingModelWork() {
        when(steps.canLookup("query-a", 4, "retrieve")).thenReturn(true);
        when(steps.issue("query-a", 3, "retrieve")).thenReturn(1);
        var calls = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            // 同一个节点的首次回查发现仍在运行，接管后取得迟到回执。
            calls.add(request.getHeaders().getFirst("X-Query-Lookup"));
            return switch (calls.size()) {
                case 1 -> throw new ResourceAccessException("response timeout");
                case 2 -> response(HttpStatus.TOO_EARLY, "{\"detail\":\"QUERY_STEP_RUNNING\"}");
                default -> response(HttpStatus.OK, "[]");
            };
        });

        assertThatThrownBy(() -> models.retrieve(run, "物流状态", List.of(), 19))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RECOVERY_PENDING");
        assertThat(models.retrieve(new Run("query-a", 4, 0), "物流状态", List.of(), 19))
                .isEmpty();
        assertThat(calls).containsExactly("false", "true", "true");
    }

    /**
     * 即使已冻结向量入口，没有回执的原轮次首次召回也须检查当前模型启停。
     */
    @Test
    void disabledEmbeddingBlocksTheFirstCallFromAFrozenRun() {
        var embedding = new RevisionReference("41", "OPENAI_EMBEDDINGS", "https://provider.invalid", "sample");
        var index = new Index<>("6", "7", "8", "digest", "fixture", List.of(), embedding);
        when(steps.issue("query-a", 3, "retrieve")).thenReturn(1);
        when(registry.invocation(41L, 10)).thenThrow(BizIllegalException.state("模型已停用"));
        var models = client((request, bytes, execution) -> {
            // 向量模型停用后，首次召回不能向 Python 发起调用。
            throw new AssertionError("停用模型的首次调用未被阻断");
        });

        assertThatThrownBy(() -> models.retrieve(run, "库存", List.of(index), 10))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.diagnostic())
                        .isEqualTo("MODEL_CONFIGURATION_UNAVAILABLE"));
    }

    /**
     * 停用后只读已登记的规划、复核和向量召回；暂时不可达能恢复同一回执。
     */
    @Test
    void disabledModelsStillReadRegisteredReceiptsAfterConnectionFailure() {
        when(steps.canLookup("query-a", 3, "plan")).thenReturn(true);
        when(steps.canLookup("query-a", 3, "semantic")).thenReturn(true);
        when(steps.canLookup("query-a", 3, "retrieve")).thenReturn(true);
        var chat = new RevisionReference("31", "OPENAI_CHAT_COMPLETIONS", "https://provider.invalid", "sample");
        var embedding = new RevisionReference("41", "OPENAI_EMBEDDINGS", "https://provider.invalid", "sample");
        when(registry.revisionReference(31L)).thenReturn(chat);
        when(registry.invocation(eq(31L), anyInt())).thenThrow(new IllegalStateException("模型已停用"));
        when(registry.invocation(eq(41L), anyInt())).thenThrow(new IllegalStateException("模型已停用"));
        var index = new Index<>("6", "7", "8", "digest", "fixture", List.of(), embedding);
        var offline = new AtomicBoolean(true);
        var models = client((request, bytes, execution) -> {
            // 恢复不能读取凭据、授权新外发或改变实际业务输入。
            assertThat(request.getHeaders().getFirst("X-Query-Lookup")).isEqualTo("true");
            assertThat(new String(bytes, StandardCharsets.UTF_8)).doesNotContain("apiKey", "timeoutSeconds");
            if (offline.get()) {
                // 持久回执当前不可达，轮次应保留为待核实。
                return response(HttpStatus.SERVICE_UNAVAILABLE, "{\"detail\":\"QUERY_CHECKPOINT_UNAVAILABLE\"}");
            }
            return switch (request.getHeaders().getFirst("X-Query-Step")) {
                case "plan" -> response(HttpStatus.OK, "{\"decision\":\"READY\"}");
                case "semantic" -> response(HttpStatus.OK, "{\"decision\":\"ALLOW\"}");
                default -> response(HttpStatus.OK, "[]");
            };
        });

        assertThatThrownBy(() -> models.plan(run, 31, 10, "库存", List.of(), List.of(), memory, null))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RECOVERY_PENDING");
        offline.set(false);
        assertThat(models.plan(run, 31, 10, "库存", List.of(), List.of(), memory, null)
                        .decision())
                .isEqualTo("READY");
        assertThat(models.check(
                        run,
                        "semantic",
                        31,
                        10,
                        new QueryModels.Review("库存", List.of(), List.of(), null, memory),
                        null,
                        null))
                .isEqualTo("ALLOW");
        assertThat(models.retrieve(run, "库存", List.of(index), 10)).isEmpty();
        verify(registry, never()).invocation(anyLong(), anyInt());
    }

    /**
     * 只有执行端确认无恢复结果才关闭轮次，并携带真正失败的阶段。
     */
    @Test
    void endsAtOriginalPhaseOnlyAfterConfirmedUnrecoverableReceipt() {
        when(steps.canLookup("query-a", 3, "plan")).thenReturn(true);
        var models = client(
                (request, bytes, execution) -> response(HttpStatus.GONE, "{\"detail\":\"QUERY_STEP_UNRECOVERABLE\"}"));
        assertThatThrownBy(() -> models.plan(run, 31, 10, "库存", List.of(), List.of(), memory, null))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> {
                    // 台账使用原规划阶段而不是接管前推进到的阶段。
                    assertThat(failure.phase()).isEqualTo("GENERATING");
                    assertThat(failure.diagnostic()).isEqualTo("QUERY_STEP_UNRECOVERABLE");
                });
    }

    /**
     * 摘要节点的澄清回读保持同一阶段，并只携带固定修订标识。
     */
    @Test
    void summaryUsesItsOwnStepAndOmitsCredentialsOnLookup() {
        when(steps.issue("query-a", 3, "history-summary")).thenReturn(1).thenReturn(0);
        when(steps.canLookup("query-a", 3, "history-summary")).thenReturn(true);
        when(registry.revisionReference(31L))
                .thenReturn(
                        new RevisionReference("31", "OPENAI_CHAT_COMPLETIONS", "https://provider.invalid", "sample"));
        when(registry.invocation(31L, 9))
                .thenReturn(new ModelInvocation(
                        "31", "OPENAI_CHAT_COMPLETIONS", "https://provider.invalid", "sample", 9, "fixture"));
        var seen = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            assertThat(request.getURI().getPath()).endsWith("/history-summary");
            assertThat(request.getHeaders().getFirst("X-Query-Step")).isEqualTo("history-summary");
            var body = new String(bytes, StandardCharsets.UTF_8);
            var lookup = request.getHeaders().getFirst("X-Query-Lookup");
            seen.add(lookup);
            if ("true".equals(lookup)) {
                // 恢复的历史依据不需要重新获取凭据。
                assertThat(body).doesNotContain("apiKey", "timeoutSeconds");
            }
            return response(HttpStatus.OK, "{\"requestIds\":[\"old\"]}");
        });

        assertThat(models.summarize(run, 31, 60, "那上周呢？", memory).requestIds()).containsExactly("old");
        var clarified = new QueryModels.Run("query-a", 3, 1);
        assertThat(models.summarize(clarified, 31, 60, "那上周呢？", memory).requestIds())
                .containsExactly("old");
        assertThat(seen).containsExactly("false", "true");
        verify(registry).invocation(31L, 9);
    }

    /**
     * 检查点已提交但首次返回暂不可用时，也能用原阶段查回真实结果。
     */
    @Test
    void serviceUnavailableCanRecoverACompletedReceipt() {
        when(steps.issue("query-a", 3, "retrieve")).thenReturn(1);
        var calls = new ArrayList<String>();
        var models = client((request, bytes, execution) -> {
            var lookup = request.getHeaders().getFirst("X-Query-Lookup");
            calls.add(lookup);
            if ("false".equals(lookup)) {
                // 首次响应因检查点确认超时返回 503，回执已经写入。
                return response(HttpStatus.SERVICE_UNAVAILABLE, "{}");
            }
            return response(HttpStatus.OK, "[]");
        });

        assertThat(models.retrieve(run, "妥投量", List.of(), 9)).isEmpty();
        assertThat(calls).containsExactly("false", "true");
    }

    /**
     * 非成功、空响应或不可解析的内部调用不会产生可执行计划。
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedResponses")
    void rejectedOrMalformedResponseFailsClosed(String scenario, ClientHttpRequestInterceptor handler) {
        when(steps.issue("query-a", 3, "retrieve")).thenReturn(1);

        assertThatThrownBy(() -> client(handler).retrieve(run, "净能耗", List.of(), 1))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("TECHNICAL_FAILURE");
    }

    /**
     * 分别核对直接拒绝和只核实原回执时返回冲突。
     */
    static Stream<Arguments> rejectedResponses() {
        ClientHttpRequestInterceptor forbidden = (request, bytes, execution) -> response(HttpStatus.FORBIDDEN, "{}");

        ClientHttpRequestInterceptor conflict = (request, bytes, execution) -> {
            // 首次调用丢失响应，只有随后查询回执时才得到冲突。
            if ("false".equals(request.getHeaders().getFirst("X-Query-Lookup"))) {
                throw new ResourceAccessException("lost reply");
            }
            return response(HttpStatus.CONFLICT, "{}");
        };

        return Stream.of(Arguments.of("访问被拒绝", forbidden), Arguments.of("回执冲突", conflict));
    }

    /**
     * 截获内部机器请求，保留实际 JSON 消息转换。
     */
    private QueryModels client(ClientHttpRequestInterceptor handler) {
        var beans = new StaticListableBeanFactory();
        beans.addBean(
                "test",
                RestClient.builder()
                        .baseUrl("http://127.0.0.1")
                        .requestInterceptor(handler)
                        .build());
        return new QueryModels(beans.getBeanProvider(RestClient.class), registry, steps);
    }

    /**
     * 使用可信的合成接口回包，避免在测试日志泄露正文。
     */
    private static MockClientHttpResponse response(HttpStatus status, String json) {
        var response = new MockClientHttpResponse(json.getBytes(StandardCharsets.UTF_8), status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return response;
    }

    /**
     * 回包缺少任何必需分区都不能继续到历史检索，等待提示必须与状态一致。
     */
    @Test
    void validatesFramesThroughRealJson() {
        var mapper = JsonMapper.builder().build();
        var valid = (ObjectNode)
                mapper.readTree(
                        """
 {"calendar":{"anchor":"2026-11-22","kind":"NONE","daily":false,"total":false,"needsMonth":false,"restated":false},
 "history":{"kind":"NEW","search":"原问","continuation":false},"targets":[],"earlier":[],"action":"WAIT","clarification":"指定哪一天？"}
 """);
        when(steps.issue("query-a", 3, "frame")).thenReturn(1);
        var input = new QueryModels.FrameInput("能耗", null, null, memory);
        assertThat(client((r, b, e) -> response(HttpStatus.OK, valid.toString()))
                        .frame(run, input)
                        .clarification())
                .isEqualTo("指定哪一天？");
        for (var key : List.of("calendar", "history", "targets", "earlier", "action", "clarification")) {
            var partial = valid.deepCopy();
            partial.remove(key);
            assertInvalidFrame(partial, input);
        }
        var restated = valid.deepCopy();
        ((ObjectNode) restated.get("calendar")).put("restated", true);
        assertInvalidFrame(restated, input);
        assertInvalidFrame(restated, new QueryModels.FrameInput("能耗", " ", null, memory));
        assertInvalidFrame(valid.deepCopy().put("action", "UNDERSTAND"), input);
        var unsupported = valid.deepCopy().put("action", "STOP");
        unsupported.remove("clarification");
        assertInvalidFrame(unsupported, input);
        assertInvalidFrame(valid.deepCopy().put("clarification", " "), input);
        assertInvalidFrame(valid.deepCopy().put("clarification", "字".repeat(181)), input);
    }

    /**
     * 通过真实 HTTP 消息转换拒绝缺失的帧字段。
     */
    private void assertInvalidFrame(ObjectNode body, QueryModels.FrameInput input) {
        var models = client((r, b, e) -> response(HttpStatus.OK, body.toString()));
        assertThatThrownBy(() -> models.frame(run, input))
                .isInstanceOfSatisfying(
                        QueryFailure.class, f -> assertThat(f.diagnostic()).isEqualTo("QUERY_PROTOCOL_INVALID"));
    }

    /**
     * 调度器不能跨阶段重放，也不能在有输出约束时降级为单重审核。
     */
    @ParameterizedTest
    @CsvSource({
        "OPEN,REVIEW,false,false",
        "COMPILED,,true,false",
        "COMPILED,REVIEW,true,false",
        "COMPILED,DUAL_REVIEW,false,false",
        "COMPILED,DUAL_REVIEW,true,true",
        "COMPILED,REVIEW,false,true"
    })
    void rejectsCrossStageReview(String stage, String action, boolean required, boolean valid) {
        var body = JsonMapper.builder()
                .build()
                .createObjectNode()
                .put("stage", stage)
                .put("action", action);
        when(steps.issue("query-a", 3, "flow-compiled")).thenReturn(1);
        var models = client((r, b, e) -> response(HttpStatus.OK, body.toString()));
        var flow = new QueryDispatch(models, new Run("query-a", 3, 0, 3));
        Long revision = required ? 17L : null;
        if (valid) {
            assertThat(flow.dualReview(revision)).isEqualTo(required);
        } else {
            assertThatThrownBy(() -> flow.dualReview(revision)).isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 新版回执必须带有完整目标和有限检索输入；无效回包不允许触发第二次外发。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "goal",
                "answer",
                "conditions",
                "blank",
                "missing",
                "oversized",
                "prompt",
                "longPrompt",
                "tooMany"
            })
    void rejectsIncompleteIntent(String field) {
        var body = (ObjectNode)
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
 {"retrievalQuery":"能耗","conditions":[],"ambiguous":false,"goal":{"answer":{"mode":"DATA","calculations":[]}}}
 """);
        switch (field) {
            case "answer" -> ((ObjectNode) body.get("goal")).remove("answer");
            case "blank" -> body.put("retrievalQuery", " ");
            case "missing" -> body.remove("retrievalQuery");
            case "oversized" -> body.put("retrievalQuery", "量".repeat(601));
            case "prompt" -> body.put("prompt", " ");
            case "longPrompt" -> body.put("prompt", "量".repeat(181));
            case "tooMany" -> body.putArray("conditions")
                    .addAll(Collections.nCopies(
                            17, JsonMapper.builder().build().createObjectNode().put("phrase", "范围")));
            default -> body.remove(field);
        }
        when(steps.issue("query-a", 3, "intent")).thenReturn(1);
        var models = client((r, b, e) -> response(HttpStatus.OK, body.toString()));
        assertThatThrownBy(() -> models.understand(new Run("query-a", 3, 0, 3), 31, 10, "能耗", memory))
                .isInstanceOf(QueryFailure.class);
        verify(steps).issue("query-a", 3, "intent");
    }

    /**
     * 可选节点未配置时不代用其他修订，已登记的解释只能由持有回读资格的工作者继续。
     */
    @Test
    void neverSubstitutesAnOptionalRevision() {
        var models = client((r, b, e) -> {
            throw new AssertionError("无资格时不应外发");
        });
        when(registry.activeBinding(ModelRegistry.HISTORY_SUMMARY)).thenReturn(null, 12L);
        when(registry.activeBinding(ModelRegistry.RAG_RERANK)).thenReturn(null, 13L);
        assertThat(models.historySummaryRevision()).isZero();
        assertThat(models.rerankRevision()).isZero();
        assertThat(models.historySummaryRevision()).isEqualTo(12);
        assertThat(models.rerankRevision()).isEqualTo(13);
        assertThatThrownBy(() -> models.explain("query-a", 2, 31, 10, "范围", List.of()))
                .hasMessage("RECOVERY_PENDING");
    }

    /**
     * 只把同版且带映射的确认字段传给范围绑定，不允许混入未确认列或指标。
     */
    @Test
    void sendsOnlyApprovedColumnMappings() {
        var mapper = JsonMapper.builder().build();
        var basis = mock(QueryCorpus.Basis.class);
        var column = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "8"),
                "8",
                1,
                "11",
                "line.state",
                mapper.readTree("""
 {"businessName":"状态","valueMappings":[{"code":"A","meaning":"运行"}]}
 """),
                List.of());
        var other = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "9"),
                "9",
                1,
                "12",
                "line.key",
                mapper.readTree("{\"valueMappings\":[]}"),
                List.of());
        var table = new GovernanceFactVO(
                new GovernanceTargetVO("1", "TABLE", "7"),
                "7",
                1,
                "10",
                "line.header",
                mapper.readTree("{}"),
                List.of());
        when(basis.facts()).thenReturn(Map.of("8", column, "9", other, "7", table));
        when(steps.issue("query-a", 3, "scope-binding")).thenReturn(1);
        var models = client((r, b, e) -> {
            assertThat(new String(b, StandardCharsets.UTF_8))
                    .contains("line.state", "运行")
                    .doesNotContain("line.key", "line.header");
            return response(HttpStatus.OK, "{\"retrievalQuery\":\"能耗\",\"conditions\":[],\"ambiguous\":false}");
        });
        assertThat(models.bindScope(run, "能耗", null, List.of(basis))).isNull();
        var intent = new QueryProtocol.Intent("能耗", List.of(), false, null, null);
        assertThat(models.bindScope(run, "能耗", intent, List.of(basis)).retrievalQuery())
                .isEqualTo("能耗");
    }
    /** 纯运算回包只能使用声明的轴和一列结果，超长值与字段越界不得交付。 */
    @Test
    void validatesCalculationRows() {
        var input = List.of(List.of("0", "A", "10"));
        for (var rows : List.of("null", "[null]", "[[\"A\",\"B\"]]", "[[\"" + "长".repeat(201) + "\"]]")) {
            // 标量模式严禁多列或未知行。
            var models = client(
                    (r, b, e) -> response(HttpStatus.OK, "{\"timed\":false,\"grouped\":false,\"rows\":" + rows + "}"));
            assertThatThrownBy(() -> models.calculate("q", null, input)).isInstanceOf(QueryFailure.class);
        }
        var models = client((r, b, e) -> {
            assertThat(r.getURI().getPath()).endsWith("/analysis-result");
            return response(HttpStatus.OK, "{\"timed\":true,\"grouped\":true,\"rows\":[[\"2026-09\",\"Lab\",null]]}");
        });
        assertThat(models.calculate("q", null, input).rows().get(0)).containsExactly("2026-09", "Lab", null);
    }
    /** 新版本拒绝旧路由。语义引擎不得要求回到提案模型，知识可以只选章。 */
    @Test
    void engineHasNoSqlProposalExit() {
        var fresh = new Run("query-a", 3, 0, 7);
        when(steps.issue("query-a", 3, "engine")).thenReturn(1);
        String intent =
                "{\"retrievalQuery\":\"载荷\",\"conditions\":[],\"ambiguous\":false,\"goal\":{\"answer\":{\"mode\":\"KNOWLEDGE\",\"calculations\":[]}}}";
        for (var action : List.of("WAIT", "GAP", "READY", "PLAN")) {
            // 合法回包不依赖 SQL 生成修订，要求回退的协议直接失败。
            String tail =
                    switch (action) {
                        case "WAIT" -> ",\"prompt\":\"请选择单位\"";
                        case "READY" -> ",\"plan\":{\"decision\":\"KNOWLEDGE\",\"binding\":\"1\",\"section\":0,\"fields\":[],\"filters\":[]}";
                        default -> "";
                    };
            var models = client((r, b, e) -> {
                assertThat(r.getURI().getPath()).endsWith("/engine");
                return response(
                        HttpStatus.OK,
                        "{\"intent\":" + intent + ",\"resolution\":{\"action\":\"" + action
                                + "\",\"conditions\":[],\"retain\":false" + tail + "}}");
            });
            assertThatThrownBy(() -> models.resolve(fresh, "route", null, null, List.of(), List.of(), null, null))
                    .isInstanceOf(QueryFailure.class);
            if ("PLAN".equals(action)) {
                assertThatThrownBy(() -> models.engine(fresh, 31, null, null, List.of(), List.of(), null, null))
                        .isInstanceOf(QueryFailure.class);
            } else {
                assertThat(models.engine(fresh, 31, null, null, List.of(), List.of(), null, null)
                                .resolution()
                                .action()
                                .name())
                        .isEqualTo(action);
            }
        }
    }
    /** 引擎回执必须明确给出范围、意图、回答用途及取数变更。 */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "null",
                "{}",
                "{\"goal\":{}}",
                "{\"goal\":{\"answer\":{\"mode\":\"DATA\",\"calculations\":[]}}}",
                "{\"conditions\":[],\"goal\":{\"answer\":{\"mode\":\"DATA\",\"calculations\":[]}}}"
            })
    void rejectsIncompleteEngineResponse(String intent) {
        var fresh = new Run("query-a", 3, 0, 7);
        when(steps.issue("query-a", 3, "engine")).thenReturn(1);
        var models = client(
                (r, b, e) -> response(
                        HttpStatus.OK,
                        "{\"intent\":" + intent
                                + ",\"resolution\":{\"action\":\"READY\",\"conditions\":[],\"plan\":{\"decision\":\"READY\"}}}"));
        assertThatThrownBy(() -> models.engine(fresh, 31, null, null, List.of(), List.of(), null, null))
                .isInstanceOf(QueryFailure.class);
    }
}
