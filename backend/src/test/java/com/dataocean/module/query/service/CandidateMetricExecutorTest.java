package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.entity.dto.MetricFilterDTO;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO.Point;
import com.dataocean.module.knowledge.service.KnowledgeReferences;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.Plan;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 候选指标与正式问数复用可信证据和 SQL 编译，验证时覆盖实际执行形状的边界。
 */
class CandidateMetricExecutorTest {

    /**
     * 候选题单的冻结业务日起点。
     */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    /**
     * 证据、目录和 JDBC 只替换外部边界。
     */
    private final Source source = mock(Source.class);

    /**
     * 模拟同一已采集来源的权威列。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 模拟知识候选持有的同版治理引用。
     */
    private final KnowledgeReferences references = mock(KnowledgeReferences.class);

    /**
     * 捕获正式只读执行提供给候选验证的观测。
     */
    private final QueryJdbc jdbc = mock(QueryJdbc.class);

    /**
     * 使用实际结构定义解码候选事实。
     */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /**
     * 当前候选待用的引用列表。
     */
    private List<Reference> selected;

    /**
     * 被测候选执行服务。
     */
    private CandidateMetricExecutor executor;

    /**
     * 建立单章节指标、业务日与数值列的固定关系。
     */
    @BeforeEach
    void prepareEvidence() {
        var object = new ObjectRef("energy", "", "readings", "TABLE", "", null, null);
        var structure = new Structure(object, List.of(), List.of(), List.of(), List.of());
        var observed = new Observation(1, 1, 1L, 10L, null, null, null, structure, null);
        when(catalog.current(source, 1L))
                .thenReturn(new GovernanceCatalog.Entry(
                        1L,
                        1,
                        false,
                        observed,
                        List.of(
                                new Column(6, 6, "business_day", "date", false, "", 1),
                                new Column(7, 7, "amount", "decimal(9,2)", false, "", 2))));
        var table = reference(0, "TABLE", 1);
        var date = reference(0, "COLUMN", 6);
        var amount = reference(0, "COLUMN", 7);
        var metric = reference(0, "METRIC", 8);
        selected = List.of(table, date, amount, metric);
        when(references.readVerified(source, selected))
                .thenReturn(Map.of(
                        table, fact(table, "计量记录", "{}", List.of()),
                        date, fact(date, "业务日", "{}", List.of()),
                        amount, fact(amount, "读数", "{}", List.of()),
                        metric, metric(metric)));
        when(jdbc.compile(any(), any())).thenAnswer(call -> new QuerySql()
                .compile(call.getArgument(0, Basis.class), call.getArgument(1, Plan.class), true, "energy"));
        executor =
                new CandidateMetricExecutor(catalog, references, jdbc, new JsonCodec(mapper), mock(Fingerprints.class));
    }

    /**
     * 保留题单的日窗口及剩余预算，发布验算在读取实际结果前须取得当期许可。
     */
    @ParameterizedTest
    @ValueSource(strings = {"SUM(readings.amount)", "SUM(readings.amount)/COUNT(DISTINCT readings.business_day)"})
    void executesSameFrozenPlanAndPreservesMissingDays(String formula) throws SQLException {
        // 逐日能耗与日均能耗采用不同公式，均须从本次命中的候选版本编译。
        var fact = references.readVerified(source, selected).get(reference(0, "METRIC", 8));
        ((ObjectNode) fact.getContent()).put("rule", formula);
        var rule = rule(DAY, DAY.plusDays(2));
        var permitted = new AtomicBoolean();
        var data = new QueryDataVO(
                List.of(),
                List.of(List.of("2026-12-01", "-4.250"), Arrays.asList("2026-12-03", null)),
                false,
                "kWh",
                "",
                null,
                null);
        doAnswer(call -> {
                    // 执行层先确认时限和许可，再交付驱动读取的真实数据。
                    QuerySql.Compiled compiled = call.getArgument(2);
                    assertThat(compiled.parameters()).containsExactly(DAY, DAY.plusDays(2));
                    Consumer<Session> permit = call.getArgument(4);
                    permit.accept(null);
                    assertThat(permitted).isTrue();
                    Predicate<QueryDataVO> capture = call.getArgument(5);
                    assertThat(capture.test(data)).isTrue();
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), any(), eq(4), any(), any());

        var observation = executor.execute(source, selected, rule, List.of(), 4, () -> permitted.set(true));

        assertThat(observation.statement()).contains("SUM(", "business_day");
        assertThat(observation.statement().contains("COUNT(DISTINCT")).isEqualTo(formula.contains("COUNT(DISTINCT"));
        assertThat(observation.values().getUnit()).isEqualTo("kWh");
        assertThat(observation.values().getPoints())
                .containsExactly(
                        new Point(DAY, "VALUE", "-4.250"),
                        new Point(DAY.plusDays(1), "MISSING", null),
                        new Point(DAY.plusDays(2), "NULL", null));
        verify(jdbc).execute(eq(source), anyString(), any(), eq(4), any(), any());
    }

    /**
     * 日期筛选不能覆盖题单冻结的业务日，缺少指标引用时也不拼接其他章节。
     */
    @Test
    void rejectsUnboundMetricAndOverriddenBusinessDay() {
        executor.verify(source, selected, rule(DAY, DAY), List.of(), "kWh");
        var other = rule(DAY, DAY);
        other.setMetricId("999");
        assertThatThrownBy(() -> executor.verify(source, selected, other, List.of()))
                .isInstanceOf(BizIllegalException.class);

        var overridden = rule(DAY, DAY.plusDays(1));
        overridden.setFilters(List.of(new MetricFilterDTO("6", "2026-12-01")));
        assertThatThrownBy(() -> executor.verify(source, selected, overridden, List.of()))
                .isInstanceOf(BizIllegalException.class);

        // 无业务日的纯计数仍须沿用独立计数题，不能让题单自行附加日期。
        var fact = references.readVerified(source, selected).get(reference(0, "METRIC", 8));
        ((ObjectNode) fact.getContent()).put("rule", "COUNT(DISTINCT readings.business_day)");
        ((ObjectNode) fact.getContent().path("metricRules"))
                .put("dateMode", "NONE")
                .remove("dateFieldId");
        assertThatThrownBy(() -> executor.verify(source, selected, rule(DAY, DAY), List.of()))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 已确认业务日的单表去重指标无需虚构第二张表，单日零值和逐日缺行分别验证。
     */
    @Test
    void executesDatedDistinctCountThroughTheApprovedMetric() throws SQLException {
        var fact = references.readVerified(source, selected).get(reference(0, "METRIC", 8));
        var content = (ObjectNode) fact.getContent();
        content.put("rule", "COUNT(DISTINCT readings.amount)");
        ((ObjectNode) content.path("metricRules")).put("unit", "种");
        fact.setLabel("不同读数种数");
        var day = rule(DAY, DAY);
        var period = rule(DAY, DAY.plusDays(1));
        executor.verify(source, selected, day, List.of(), "种");
        executor.verify(source, selected, period, List.of(), "种");

        // 仅代替源端回读，使用正式编译器检查投影、日期参数和确认单位。
        doAnswer(call -> {
                    // 查询窗口固定，单日无记录的计数为零，多日按源端分组保留缺行。
                    QuerySql.Compiled compiled = call.getArgument(2);
                    assertThat(compiled.sql()).contains("COUNT(DISTINCT", "amount", "business_day");
                    assertThat(compiled.unit()).isEqualTo("种");
                    boolean trend = compiled.sql().contains("GROUP BY");
                    assertThat(compiled.parameters()).isEqualTo(trend ? List.of(DAY, DAY.plusDays(1)) : List.of(DAY));
                    var rows = trend ? List.of(List.of(DAY.toString(), "2")) : List.of(List.of("0"));
                    Consumer<Session> permit = call.getArgument(4);
                    permit.accept(null);
                    Predicate<QueryDataVO> capture = call.getArgument(5);
                    assertThat(capture.test(new QueryDataVO(List.of(), rows, false, "种", "", null, null)))
                            .isTrue();
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), any(), eq(4), any(), any());
        var permitted = new AtomicBoolean();
        var first = executor.execute(source, selected, day, List.of(), 4, () -> permitted.set(true));
        assertThat(permitted).isTrue();
        assertThat(first.values().getPoints()).containsExactly(new Point(DAY, "VALUE", "0"));
        permitted.set(false);
        var next = executor.execute(source, selected, period, List.of(), 4, () -> permitted.set(true));
        assertThat(permitted).isTrue();
        assertThat(next.values().getPoints())
                .containsExactly(new Point(DAY, "VALUE", "2"), new Point(DAY.plusDays(1), "MISSING", null));
    }

    /**
     * 截断、不合法值、重复日和窗口外日期均禁止形成候选通过依据。
     */
    @Test
    void rejectsInvalidObservedRanges() throws SQLException {
        var rule = rule(DAY, DAY.plusDays(1));
        assertThatThrownBy(() -> CandidateMetricExecutor.observed(rule, data(List.of(), true)))
                .isInstanceOf(SQLException.class)
                .hasMessage("INVALID_METRIC_ROWS");
        assertThatThrownBy(() -> CandidateMetricExecutor.observed(rule, data(List.of(List.of("2026-12-01")), false)))
                .isInstanceOf(SQLException.class)
                .hasMessage("INVALID_METRIC_SHAPE");
        assertThatThrownBy(
                        () -> CandidateMetricExecutor.observed(rule, data(List.of(List.of("2026-12-03", "4")), false)))
                .isInstanceOf(SQLException.class)
                .hasMessage("INVALID_METRIC_DAY");
        assertThatThrownBy(() -> CandidateMetricExecutor.observed(
                        rule, data(List.of(List.of("2026-12-01", "4"), List.of("2026-12-01", "5")), false)))
                .isInstanceOf(SQLException.class)
                .hasMessage("INVALID_METRIC_DAY");
        assertThatThrownBy(() ->
                        CandidateMetricExecutor.observed(rule, data(List.of(List.of("2026-12-01", "NaN")), false)))
                .isInstanceOf(SQLException.class)
                .hasMessage("INVALID_METRIC_VALUE");
        assertThat(CandidateMetricExecutor.observed(rule(DAY, DAY), data(List.of(List.of("0.000")), false))
                        .getPoints())
                .containsExactly(new Point(DAY, "VALUE", "0.000"));
    }

    /**
     * 真实业务定义从治理确认快照复用，题单仅选择指标编号和业务日。
     */
    private GovernanceFactVO metric(Reference reference) {
        return fact(
                reference,
                "实际能耗",
                """
                {"rule":"SUM(readings.amount)","metricRules":{"dateMode":"BUSINESS_DAY","dateFieldId":"6",
                "fixedFilters":[],"unitMode":"FIXED","unit":"kWh"}}
                """,
                List.of(new GovernanceTargetVO("1", "COLUMN", "6"), new GovernanceTargetVO("1", "COLUMN", "7")));
    }

    /**
     * 依据仅使用测试中的稳定对象、世代及事实修订。
     */
    private Reference reference(int section, String kind, long id) {
        return new Reference(section, 2, 1, 1, kind, id, id + 200, 10, true, kind);
    }

    /**
     * 提供与固定引用对应的治理结构。
     */
    private GovernanceFactVO fact(Reference reference, String label, String json, List<GovernanceTargetVO> basis) {
        return new GovernanceFactVO(
                new GovernanceTargetVO("1", reference.kind(), Long.toString(reference.targetId())),
                Long.toString(reference.factRevisionId()),
                1,
                "10",
                label,
                mapper.readTree(json),
                basis);
    }

    /**
     * 建立只指定业务日期、尚未下发到 JDBC 的题单。
     */
    private KnowledgeMetricRuleDTO rule(LocalDate start, LocalDate end) {
        return new KnowledgeMetricRuleDTO("8", start, end, List.of());
    }

    /**
     * 构造源端结果形状用于验证拒绝条件。
     */
    private QueryDataVO data(List<List<String>> rows, boolean truncated) {
        return new QueryDataVO(List.of(), rows, truncated, "kWh", "", null, null);
    }

    /**
     * 单日只能有一行，趋势只可返回窗口内的日期。非法快照必须报告受控错误。
     */
    @Test
    void refusesIncompleteObservations() {
        var single = rule(DAY, DAY);
        var period = rule(DAY, DAY.plusDays(1));
        for (var invalid : Arrays.asList(
                null, data(null, false), data(List.of(), false), data(List.of(List.of("1"), List.of("2")), false))) {
            assertThatThrownBy(() -> CandidateMetricExecutor.observed(single, invalid))
                    .isInstanceOf(SQLException.class)
                    .hasMessage("INVALID_METRIC_ROWS");
        }
        for (var invalid :
                List.of(data(Collections.singletonList(null), false), data(List.of(Arrays.asList(null, "2")), false))) {
            assertThatThrownBy(() -> CandidateMetricExecutor.observed(period, invalid))
                    .isInstanceOf(SQLException.class)
                    .hasMessage("INVALID_METRIC_SHAPE");
        }
        assertThatThrownBy(() -> CandidateMetricExecutor.observed(
                        period, data(List.of(List.of(DAY.minusDays(1).toString(), "4")), false)))
                .hasMessage("INVALID_METRIC_DAY");
    }

    /**
     * 候选验证不得跳过来源字段、公式或日期绑定，存在未获准的条件时不能编译。
     */
    @Test
    void rejectsIncompleteCandidateMetadata() {
        var rule = rule(DAY, DAY);
        rule.setFilters(null);
        executor.verify(source, selected, rule, List.of());
        rule.setFilters(List.of(new MetricFilterDTO("7", "2.5")));
        executor.verify(source, selected, rule, List.of());
        rule.setFilters(List.of(new MetricFilterDTO("404", "3")));
        assertThatThrownBy(() -> executor.verify(source, selected, rule, List.of()))
                .isInstanceOf(BizIllegalException.class);
        rule.setFilters(List.of());
        var content = (ObjectNode) references
                .readVerified(source, selected)
                .get(reference(0, "METRIC", 8))
                .getContent();
        for (var invalid : List.of("unknown", "SUM(readings.missing)")) {
            content.put("rule", invalid);
            assertThatThrownBy(() -> executor.verify(source, selected, rule, List.of()))
                    .isInstanceOf(BizIllegalException.class);
        }
        content.put("rule", "SUM(readings.amount)");
        var rules = (ObjectNode) content.path("metricRules");
        rules.put("dateMode", "NONE").remove("dateFieldId");
        assertThatThrownBy(() -> executor.verify(source, selected, rule, List.of()))
                .isInstanceOf(BizIllegalException.class);
        content.remove("metricRules");
        assertThatThrownBy(() -> executor.verify(source, selected, rule, List.of()))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 相同指标散布于多个章节时，先核实最终 SQL、参数和单位完全一致，顺序不影响结论。
     */
    @ParameterizedTest
    @ValueSource(strings = {"same", "statement", "unit", "parameter"})
    void rejectsDisagreeingCompiledSections(String variant) {
        var facts = new HashMap<>(references.readVerified(source, selected));
        references
                .readVerified(source, selected)
                .forEach((ref, item) -> facts.put(reference(1, ref.kind(), ref.targetId()), item));
        var all = List.copyOf(facts.keySet());
        when(references.readVerified(source, all)).thenReturn(facts);
        var first = mock(QuerySql.Compiled.class);
        var second = mock(QuerySql.Compiled.class);
        for (var compiled : List.of(first, second)) {
            when(compiled.columns()).thenReturn(List.of(new QueryColumnVO("value", "读数")));
            when(compiled.sql()).thenReturn("SELECT amount FROM readings WHERE business_day=?");
            when(compiled.unit()).thenReturn("kWh");
            when(compiled.parameters()).thenReturn(List.of(DAY));
        }
        switch (variant) {
            case "statement" -> when(second.sql()).thenReturn("SELECT amount FROM backup WHERE business_day=?");
            case "unit" -> when(second.unit()).thenReturn("Wh");
            case "parameter" -> when(second.parameters()).thenReturn(List.of(DAY.plusDays(1)));
        }
        doReturn(first, second).when(jdbc).compile(any(), any());
        if ("same".equals(variant)) {
            executor.verify(source, all, rule(DAY, DAY), List.of());
        } else {
            assertThatThrownBy(() -> executor.verify(source, all, rule(DAY, DAY), List.of()))
                    .isInstanceOf(BizIllegalException.class)
                    .hasMessageContaining("不一致");
        }
        verify(jdbc, times(2)).compile(any(), any());
    }
}
