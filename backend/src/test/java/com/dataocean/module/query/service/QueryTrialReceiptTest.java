package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO.Point;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestDraftDTO.CountRule;
import com.dataocean.module.knowledge.entity.vo.KnowledgeTestVO.Content;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.entity.vo.QueryEvidenceVO;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RunInput;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;
import com.dataocean.module.query.service.QueryTrial.Result;
import com.dataocean.module.query.service.QueryUsage.FactRef;
import com.dataocean.module.query.service.QueryUsage.KnowledgeRef;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 使用真实落盘格式回读工作者交付，逐项破坏可影响发布决定的凭据。
 */
class QueryTrialReceiptTest {

    /**
     * 问数和审核题指向同一份文档。
     */
    private static final KnowledgeRef BASIS = new KnowledgeRef("8", "build", "11", 2, List.of("QUERY_BASIS"));

    /**
     * 取数必须使用审批的指标。
     */
    private static final FactRef METRIC = new FactRef("METRIC", "5", "7", "70");

    /**
     * 关联证据必须来自实际编译。
     */
    private static final FactRef RELATION = new FactRef("RELATION", "5", "6", "60");

    /**
     * 只隔离持久层，不替代协议读写或结果比较。
     */
    private final Request row = mock(Request.class);

    /**
     * 独立核对当前工作流配置。
     */
    private final QueryModels models = mock(QueryModels.class);

    /**
     * 保留嵌套字段、缺省值及十进制文本的原始形状。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 每题从一份有效回执开始。
     */
    private QueryTrial trials;

    /**
     * 初始化真实审核题和可修改的执行凭证。
     */
    @BeforeEach
    void loadExecution() {
        var requests = mock(QueryRequestMapper.class);
        trials = new QueryTrial(requests, models, json, mock(Fingerprints.class));
        when(requests.get("request")).thenReturn(row);
        when(row.validation()).thenReturn(true);
        when(row.sourceId()).thenReturn(5L);
        when(row.question()).thenReturn("检修记录");
        when(row.bindingId()).thenReturn(8L);
        frozen(7, 0L, null);
        when(models.revision(anyString())).thenReturn(9L);
        when(models.rerankRevision()).thenReturn(3L);
        when(row.state()).thenReturn("RESULT_DELIVERED");
        when(row.executionState()).thenReturn("SUCCEEDED");
        when(row.executionId()).thenReturn("sql");
        var condition = new Condition(new Field("station", "stage"), "01");
        plan(
                new Plan(
                        "QUERY",
                        null,
                        "8",
                        "COUNT_DISTINCT",
                        "7",
                        null,
                        List.of(),
                        List.of(condition),
                        null,
                        null,
                        null),
                "11",
                "SELECT ...");
        lineage(BASIS, METRIC, RELATION);
        result(List.of(List.of("3")));
    }

    /**
     * 同一题的原始计划和实际命中位置须同时可追溯。
     */
    private void plan(Plan plan, String revision, String sql) {
        var evidence = new QueryEvidenceVO("检修", 1, revision, 2);
        when(row.reasoning()).thenReturn(json.write(new Reasoning(evidence, sql, List.of(), List.of(), plan, 1L)));
    }

    /**
     * 结果相同的其他对象、构建或治理事实不能作为本题凭据。
     */
    private void lineage(KnowledgeRef basis, FactRef... facts) {
        var column = new QueryUsage.ColumnRef("8", "9", List.of("FILTER"));
        var table = new QueryUsage.ObjectRef("5", 1, "7", List.of(column));
        when(row.usageRefs())
                .thenReturn(json.write(new QueryUsage(1, List.of(basis), List.of(table), List.of(facts), List.of())));
    }

    /**
     * 使用 JDBC 交付的文本形态，保留行列边界。
     */
    private void result(List<List<String>> rows) {
        var data = new QueryDataVO();
        data.setUnit("次");
        data.setRows(rows);
        when(row.result()).thenReturn(json.write(data));
    }

    /**
     * 计数规则独立于实际计划构造。
     */
    private Content count() {
        var rule = new CountRule();
        rule.setCategoryId("8");
        rule.setCategoryValue("01");
        rule.setRelationId("6");
        rule.setMetricId("7");
        return new Content("NUMERIC", "CAPABILITY", "检修记录", 3L, "", "", rule, "11", null, null, null);
    }

    /**
     * 通过与验证轮询完全相同的入口读取。
     */
    private Result assess(Content test) {
        return trials.assess("request", 5, 8, "build", test, null);
    }

    /**
     * 请求必须属于当前源和原题，运行中不得失败或重新派发。
     */
    @Test
    void rejectsMismatchedRequestsAndWaitsForRunningOnes() {
        var test = count();
        assertThat(trials.assess("absent", 5, 8, "build", test, null)).isEqualTo(new Result(false, "TRIAL_MISMATCH"));
        assertThat(trials.assess("request", 7, 8, "build", test, null)).isEqualTo(new Result(false, "TRIAL_MISMATCH"));
        when(row.state()).thenReturn("RUNNING");
        assertThat(assess(test)).isNull();
        when(row.state()).thenReturn("TECHNICAL_FAILURE");
        when(row.failureCode()).thenReturn("MODEL_RESULT_UNKNOWN", "private provider details");
        assertThat(assess(test)).isEqualTo(new Result(false, "MODEL_RESULT_UNKNOWN"));
        assertThat(assess(test)).isEqualTo(new Result(false, "TECHNICAL_FAILURE"));
        when(row.question()).thenReturn("另一道题");
        assertThat(assess(test)).isEqualTo(new Result(false, "TRIAL_MISMATCH"));
    }

    /**
     * 仅主查询真实命中的候选构建可用于对账，辅助参数片段不能冒充查询依据。
     */
    @Test
    void requiresExactPrimaryBasisAndFacts() {
        var test = count();
        assertThat(assess(test)).isEqualTo(new Result(true, "RESULT_DELIVERED"));
        assertThat(trials.relations("request")).containsExactly("6");
        assertThat(trials.relations("absent")).isEmpty();
        lineage(BASIS, METRIC);
        assertThat(assess(test)).isEqualTo(new Result(false, "WRONG_RELATION"));
        lineage(BASIS, RELATION);
        assertThat(assess(test)).isEqualTo(new Result(false, "WRONG_METRIC"));
        for (var ref : List.of(
                new KnowledgeRef("9", "build", "11", 2, BASIS.usages()),
                new KnowledgeRef("8", "old", "11", 2, BASIS.usages()),
                new KnowledgeRef("8", "build", "10", 2, BASIS.usages()),
                new KnowledgeRef("8", "build", "11", 2, List.of("PARAMETER_BASIS")))) {
            // 每次只破坏一种定位，防止其他条件短路掩盖错误。
            lineage(ref, METRIC, RELATION);
            assertThat(assess(test)).as(ref.toString()).isEqualTo(new Result(false, "WRONG_BINDING"));
        }
    }

    /**
     * 成功状态不能替代实际执行记录，缺少任一受控凭据都要阻断。
     */
    @ParameterizedTest
    @ValueSource(strings = {"binding", "execution", "id", "result", "usage", "reasoning"})
    void rejectsIncompleteExecution(String missing) {
        switch (missing) {
            case "binding" -> when(row.bindingId()).thenReturn(9L);
            case "execution" -> when(row.executionState()).thenReturn("NOT_SUBMITTED");
            case "id" -> when(row.executionId()).thenReturn(null);
            case "result" -> when(row.result()).thenReturn(null);
            case "usage" -> when(row.usageRefs()).thenReturn(null);
            case "reasoning" -> when(row.reasoning()).thenReturn(null);
        }
        assertThat(assess(count())).isEqualTo(new Result(false, "MISSING_EXECUTION"));
    }

    /**
     * 单值计数不可接受差异值、额外维度、无行或额外结果。
     */
    @Test
    void refusesAccidentalCountMatches() {
        var test = count();
        for (var rows :
                List.of(List.of(List.of("4")), List.of(List.of("3", "3")), List.of(List.of("3"), List.of("3")))) {
            // 首行首列相同不能代替整个结果相同。
            result(rows);
            assertThat(assess(test)).isEqualTo(new Result(false, "RESULT_MISMATCH"));
        }
        result(List.of());
        assertThat(assess(test)).isEqualTo(new Result(false, "RESULT_MISMATCH"));
        result(List.of(List.of("3")));
        test.getCountRule().setCategoryValue("02");
        assertThat(assess(test)).isEqualTo(new Result(false, "PLAN_MISMATCH"));
    }

    /**
     * 独立规则与实际参数必须完全一致，错误数值由真实比较器拒绝。
     */
    @Test
    void checksMetricFingerprintAndObservation() {
        var day = LocalDate.of(2026, 2, 1);
        var metric = new KnowledgeMetricRuleDTO("7", day, day, List.of());
        var expected = new KnowledgeMetricValuesDTO("次", List.of(new Point(day, "VALUE", "3.00")));
        var test = new Content("METRIC", "CAPABILITY", "检修记录", null, "", "", null, "11", metric, expected, null);
        var time = new TimeSelection(null, "TREND", day.toString(), day.toString(), false);
        plan(
                new Plan("QUERY", null, "8", "SUM", "7", null, List.of(), List.of(), time, null, null),
                "11",
                "SELECT ...");
        var reference = new byte[] {1, 2};
        assertThat(assess(test)).isEqualTo(new Result(false, "PLAN_MISMATCH"));
        assertThat(trials.assess("request", 5, 8, "build", test, reference))
                .isEqualTo(new Result(false, "PLAN_MISMATCH"));
        when(row.executionFingerprint()).thenReturn(new byte[] {1, 3});
        assertThat(trials.assess("request", 5, 8, "build", test, reference))
                .isEqualTo(new Result(false, "PLAN_MISMATCH"));
        when(row.executionFingerprint()).thenReturn(reference);
        assertThat(trials.assess("request", 5, 8, "build", test, reference))
                .isEqualTo(new Result(true, "RESULT_DELIVERED"));
        result(List.of(List.of("无")));
        assertThat(trials.assess("request", 5, 8, "build", test, reference))
                .isEqualTo(new Result(false, "RESULT_MISMATCH"));
    }

    /**
     * 解释题要能定位审核文档的实际片段，不能有业务 SQL 痕迹。
     */
    @Test
    void checksKnowledgeReceiptAgainstReviewedRevision() {
        var test = new Content("EXPLANATION", "BOUNDARY", "检修记录", null, "", "", null, "11", null, null, null);
        when(row.state()).thenReturn("KNOWLEDGE_DELIVERED");
        when(row.executionState()).thenReturn("NOT_SUBMITTED");
        when(row.executionId()).thenReturn(null);
        when(row.usageRefs()).thenReturn(null);
        when(row.result()).thenReturn(null);
        var plan = new Plan("KNOWLEDGE", null, "8", null, null, null, List.of(), List.of(), null, null, 2);
        plan(plan, "11", null);
        assertThat(assess(test)).isEqualTo(new Result(true, "KNOWLEDGE_DELIVERED"));
        assertThat(trials.relations("request")).isEmpty();
        when(row.executedAt()).thenReturn(LocalDateTime.of(2026, 2, 1, 12, 0));
        assertThat(assess(test)).isEqualTo(new Result(false, "UNEXPECTED_SQL"));
        when(row.executedAt()).thenReturn(null);
        plan(plan, "10", null);
        assertThat(assess(test)).isEqualTo(new Result(false, "WRONG_BINDING"));
        plan(plan, "11", "SELECT ...");
        assertThat(assess(test)).isEqualTo(new Result(false, "UNEXPECTED_SQL"));
        when(row.reasoning()).thenReturn(null);
        assertThat(assess(test)).isEqualTo(new Result(false, "WRONG_BINDING"));
    }

    /**
     * 预期拒答即使状态正确，也不能留有派发凭据、业务结果或冒充关联覆盖的执行血缘。
     */
    @ParameterizedTest
    @ValueSource(strings = {"PERMISSION_DENIED", "KNOWLEDGE_INSUFFICIENT", "WAITING", "OUT_OF_SCOPE"})
    void requiresNoExecutionTracesForNegativeCases(String action) {
        var test = new Content("EXPLANATION", "BOUNDARY", "检修记录", null, "", "", null, "11", null, null, action);
        when(row.state()).thenReturn(action);
        when(row.executionState()).thenReturn("NOT_SUBMITTED");
        when(row.executionId()).thenReturn(null);
        when(row.bindingId()).thenReturn(null);
        // 每次只留下一个执行痕迹，避免其他检查提前拒绝而遮住回归。
        var statement = row.reasoning();
        when(row.reasoning()).thenReturn(null);
        assertThat(trials.relations("request")).isEmpty();
        when(row.result()).thenReturn(null);
        assertThat(assess(test)).isEqualTo(new Result(false, "UNEXPECTED_SQL"));
        when(row.usageRefs()).thenReturn(null);
        when(row.executionFingerprint()).thenReturn(new byte[] {1}).thenReturn(null);
        assertThat(assess(test)).isEqualTo(new Result(false, "UNEXPECTED_SQL"));
        when(row.sourceSession()).thenReturn("session").thenReturn(null);
        assertThat(assess(test)).isEqualTo(new Result(false, "UNEXPECTED_SQL"));
        when(row.result()).thenReturn("{}").thenReturn(null);
        assertThat(assess(test)).isEqualTo(new Result(false, "UNEXPECTED_SQL"));
        // 即使删除了所有许可痕迹，仍不允许负例保留准备执行的语句。
        when(row.reasoning()).thenReturn(statement);
        assertThat(assess(test)).isEqualTo(new Result(false, "UNEXPECTED_SQL"));
        when(row.reasoning()).thenReturn(null);
        assertThat(assess(test)).isEqualTo(new Result(true, action));
    }

    /**
     * 复验直接读取持久化快照，不能通过当前模型目录替它补齐旧修订。
     */
    private void frozen(int version, long generation, Long repair) {
        var input = new RunInput(
                "scope",
                null,
                List.of(8L),
                generation,
                9,
                9L,
                repair,
                9L,
                null,
                null,
                3L,
                null,
                null,
                null,
                List.of(),
                version);
        when(row.runInput()).thenReturn(json.write(input));
    }

    /**
     * 任一关键模型修订漂移都会使原成绩失效。
     */
    @ParameterizedTest
    @ValueSource(strings = {"sql-semantic-check", "intent", "output-meaning"})
    void invalidatesChangedModel(String node) {
        assertThat(trials.current("request", 8)).isTrue();
        when(models.revision(node)).thenReturn(10L);
        assertThat(trials.current("request", 8)).isFalse();
    }

    /**
     * 配置变化、不可用或混用普通用户请求时不可沿用历史成绩。
     */
    @Test
    void rejectsStaleAndUnavailableWorkflows() {
        assertThat(trials.current("absent", 8)).isFalse();
        assertThat(trials.current("request", 9)).isFalse();
        // 其余节点相同也不能沿用旧工作流或包含提案修订的成绩。
        frozen(6, 0L, null);
        assertThat(trials.current("request", 8)).isFalse();
        frozen(7, 9L, null);
        assertThat(trials.current("request", 8)).isFalse();
        frozen(7, 0L, 2L);
        assertThat(trials.current("request", 8)).isFalse();
        frozen(7, 0L, null);
        when(models.rerankRevision()).thenReturn(4L, 3L);
        assertThat(trials.current("request", 8)).isFalse();
        when(models.revision("intent")).thenThrow(QueryFailure.modelUnavailable());
        assertThat(trials.current("request", 8)).isFalse();
        when(row.validation()).thenReturn(false);
        assertThat(trials.current("request", 8)).isFalse();
        assertThat(trials.relations("request")).isEmpty();
    }
}
