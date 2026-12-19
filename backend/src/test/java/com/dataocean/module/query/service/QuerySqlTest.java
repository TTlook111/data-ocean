package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.entity.dto.MetricFilterDTO;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryCorpus.Table;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Grouping;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.QueryGoal;
import com.dataocean.module.query.service.QueryProtocol.Ranking;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 校验首条库存场景中暴露的双列运算偏差及实际目录边界。
 */
class QuerySqlTest {

    /**
     * 输出单位以用户明确的指令为准。输入字段、排序和展示要求都不推断为单位。
     */
    @Test
    void checksRequestedUnitsWithoutGuessingFromInputNames() {
        QueryMetricOutput.checkQuestion("按品类列出折前成交额，用当时成交单价乘售出数量，单位元。", "元");
        QueryMetricOutput.checkQuestion("按日期从早到晚展示。", "吨");
        QueryMetricOutput.checkQuestion("按每月展示", "件");
        QueryMetricOutput.checkQuestion("各分店的客单价，按元每笔报。", "元/笔");
        QueryMetricOutput.checkQuestion("每人耗时，单位为小时／人。", "小时/人");
        QueryMetricOutput.requireUnit(" ", "吨");
        QueryMetricOutput.checkMeasured(null, "运费", null, "元");
        QueryMetricOutput.checkMeasured(null, "运费", "单位元", "元");
        QueryMetricOutput.checkMeasured("元", "运费", null, "");
        QueryMetricOutput.checkMeasured("元", "运费", null, null);
        assertThatThrownBy(() -> QueryMetricOutput.checkMeasured(null, "运费", "单位美元", "元"))
                .isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> QueryMetricOutput.checkMeasured("美元", "运费", null, "元"))
                .isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> QueryMetricOutput.checkQuestion("只计付款成功的订单，按元每笔报。", "元/件"))
                .isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> QueryMetricOutput.checkQuestion("按实际卖出的数量加权，单位元/件。", "元"))
                .isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> QueryMetricOutput.checkQuestion("输出单位：kWh", null))
                .isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> QueryMetricOutput.checkQuestion("单位为MW", "mW")).isInstanceOf(QueryFailure.class);
    }

    /**
     * 即使命中了唯一的求和公式，未确认的均值名称也不能借用总额的字段。
     */
    @Test
    void rejectsUnconfirmedMetricWithSamePhysicalInput() {
        var total = new Field("orders", "amount");
        var average = new Plan("READY", null, "1", "SUM", "每单均额", "元/笔", List.of(total), List.of());
        assertThatThrownBy(() -> new QuerySql().compile(orderBasis(), average, true, "sales"))
                .isInstanceOf(QueryFailure.class);
        // 旧计划没有指定名称时仍须通过唯一公式和字段核验，去重计数不接受求和后缀。
        for (var name : new String[] {null, " "}) {
            var legacy = new Plan("READY", null, "1", "SUM", name, null, List.of(total), List.of());
            assertThat(new QuerySql()
                            .compile(orderBasis(), legacy, true, "sales")
                            .columns()
                            .get(0)
                            .getLabel())
                    .isEqualTo("订单金额");
        }
        var count = new Plan("READY", null, "1", "COUNT_DISTINCT", "设备总量", null, List.of(total), List.of());
        assertThat(QueryMetricOutput.matchesName(count, "设备")).isFalse();
    }

    /**
     * 用能耗指标复现长名称被截短后选错度量表的情形。真实字段只从同版正式指标恢复。
     */
    @Test
    void restoresOnlyTheExplicitLongerMeasureBeforeResolvingInputs() {
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        var data = orderBasis();
        var basis = new Basis(null, binding, 0, "指标", data.tables(), data.fields(), data.facts(), data.labels());
        var total = data.facts().get("80");
        total.setLabel("能耗");
        var net = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "99"),
                "99",
                1,
                "10",
                "净能耗",
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
                {"rule":"SUM(orders.gross_amount)","metricRules":{"dateMode":"NONE","fixedFilters":[],"unitMode":"FIXED","unit":"度"}}
                """),
                List.of(new GovernanceTargetVO("1", "COLUMN", "17")));
        data.facts().put("99", net);
        var bases = List.of(basis);
        var question = "北站每日净能耗是多少度？";
        var time = new TimeSelection(data.fields().get("16"), "TREND", "2026-11-01", "2026-11-02", false);
        var filters = List.of(new Condition(data.fields().get("15"), "北站"));
        var proposal = new Plan(
                "READY", null, "1", "SUM", "能耗", "度", List.of(data.fields().get("13")), filters, time);
        var sql = new QuerySql();
        var full = QueryMetricOutput.restoreFullName(question, proposal, bases);
        var actual = sql.completeMetricFields(full, bases);
        assertThat(actual.metric()).isEqualTo("净能耗");
        assertThat(actual.fields()).containsExactly(data.fields().get("17"));
        assertThat(actual.filters()).isEqualTo(filters);
        assertThat(actual.time()).isEqualTo(time);
        assertThat(sql.compile(basis, actual, true, "sales").sql()).contains("SUM(t0.`gross_amount`)", "GROUP BY");
        assertThat(QueryMetricOutput.restoreFullName(question, actual, bases)).isSameAs(actual);
        assertThat(QueryMetricOutput.restoreFullName("北站的趋势", proposal, bases)).isSameAs(proposal);
        // 既有口径语义不一致、明确明细及缺少发布时绝不补写另一套公式。
        for (var name : new String[] {null, "", "用量"}) {
            var other = new Plan("READY", null, "1", "SUM", name, null, proposal.fields(), filters);
            assertThat(QueryMetricOutput.restoreFullName(question, other, bases))
                    .isSameAs(other);
        }
        var detail = new Plan("READY", null, "1", "VALUES", "能耗", null, proposal.fields(), filters);
        assertThat(QueryMetricOutput.restoreFullName(question, detail, bases)).isSameAs(detail);
        var unclear = new Plan("CLARIFY", "范围？", "1", "SUM", "能耗", null, proposal.fields(), filters);
        assertThat(QueryMetricOutput.restoreFullName(question, unclear, bases)).isSameAs(unclear);
        assertThat(sql.completeMetricFields(full, List.of()).fields()).isEmpty();
    }

    /**
     * 固定单位属于确认指标，不能因为公式输入含数量、单价或价格就接受错误的分母。
     */
    @Test
    void keepsConfirmedOutputUnitSeparateFromInputUnits() {
        var compiler = new QuerySql();
        var amount = new Field("orders", "amount");
        var basis = orderBasis();
        var metric = basis.facts().get("80");
        metric.setLabel("设备能耗强度");
        var rules = (ObjectNode) metric.getContent().path("metricRules");
        rules.put("unitMode", "FIXED").put("unit", "千瓦时/台");
        var conflict = new Plan("READY", null, "1", "SUM", "设备能耗强度", "千瓦时/次", List.of(amount), List.of());
        assertThatThrownBy(() -> compiler.compile(basis, conflict, true, "sales"))
                .isInstanceOf(QueryFailure.class);
        var equivalent = new Plan("READY", null, "1", "SUM", "设备能耗强度", "千瓦时每台", List.of(amount), List.of());
        assertThat(compiler.compile(basis, equivalent, true, "sales").unit()).isEqualTo("千瓦时/台");
    }

    /**
     * 跨片段仅补分组，不能借其他版本、同名异表、无关联表或其他指标绕开编译。
     */
    @Test
    void bindsOneVerifiedDimensionAndKeepsBothFragments() {
        var data = orderBasis();
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        when(binding.documentRevisionId()).thenReturn(2L);
        var amount = data.fields().get("13");
        var group = data.fields().get("15");
        var metric = new Basis(
                null,
                binding,
                0,
                "金额",
                Map.of("orders", data.tables().get("orders")),
                Map.of("13", amount),
                data.facts(),
                Map.of(amount, "金额"));
        var dimension = new Basis(null, binding, 1, "网点", data.tables(), data.fields(), Map.of(), data.labels());
        var plan = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                List.of(amount),
                List.of(),
                null,
                new Grouping(group, null, null));
        var sql = new QuerySql();
        assertThatThrownBy(() -> sql.compile(metric, plan, true, "sales")).isInstanceOf(QueryFailure.class);
        var merged = QueryCorpus.groupedBases(List.of(metric), List.of(dimension), plan)
                .get(0);
        assertThat(metric.labels()).doesNotContainKey(group);
        var compiled = sql.compile(merged, plan, true, "sales");
        assertThat(compiled.sql()).contains("GROUP BY", "outlet_label", "SUM(");
        assertThat(compiled.usage().withBasis(merged, List.of(), List.of()).knowledge())
                .extracting(QueryUsage.KnowledgeRef::fragment)
                .containsExactly(0, 1);
        assertThat(compiled.usage().withBasis(merged, List.of(), List.of()).schemaVersion())
                .isEqualTo(2);
        // 跨表去重时，附加状态和编号即使无法按原话确认，也不能删掉后按全量计算。
        var state = new Condition(data.fields().get("18"), "ACTIVE");
        var guessed = new Condition(data.fields().get("14"), "1");
        var count = new Plan(
                "READY",
                null,
                "1",
                "COUNT_DISTINCT",
                "任务数",
                "笔",
                List.of(data.fields().get("103")),
                List.of(state, guessed),
                null,
                new Grouping(data.fields().get("32"), null, null));
        var question = "按区域统计已完成的不同任务，多行也只计算一次";
        assertThat(QuerySql.needsGroupScope(merged, count, List.of(), question)).isTrue();
        var cleaned = sql.withTime(count, List.of(), null);
        assertThat(QuerySql.needsGroupScope(merged, cleaned, List.of(), question))
                .isTrue();
        assertThat(QuerySql.needsGroupScope(merged, cleaned, List.of(state), question))
                .isFalse();
        assertThat(QuerySql.needsGroupScope(merged, count, List.of(state), question))
                .isTrue();
        // 跨发布、同名替换和二次组合均不成为候选。
        var foreign = new Basis(
                null, mock(Binding.class), 1, "其他版本", data.tables(), data.fields(), data.facts(), data.labels());
        var replaced =
                new Basis(null, binding, 2, "不同目录", orderBasis().tables(), data.fields(), data.facts(), data.labels());
        assertThat(QueryCorpus.groupedBases(List.of(metric), List.of(foreign, replaced, merged), plan))
                .isEmpty();
        // 有分组字段但没有治理连接键时，不得产生笛卡尔积。
        var disconnected = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                List.of(amount),
                List.of(),
                null,
                new Grouping(data.fields().get("32"), null, null));
        var incomplete = QueryCorpus.groupedBases(List.of(metric), List.of(dimension), disconnected)
                .get(0);
        assertThatThrownBy(() -> sql.compile(incomplete, disconnected, true, "sales"))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 固定同版指标的有序输入和独立于公式的输出单位。
     */
    private Plan calculation(Basis basis, String rule, String operation, String unit, String... ids) {
        var metric = basis.facts().get("80");
        metric.setLabel("核算指标");
        metric.setDependencies(Arrays.stream(ids)
                .map(id -> new GovernanceTargetVO("1", "COLUMN", id))
                .toList());
        var definition = (ObjectNode) metric.getContent();
        definition.put("rule", rule);
        ((ObjectNode) definition.path("metricRules")).put("unitMode", "FIXED").put("unit", unit);
        var fields = Arrays.stream(ids).map(basis.fields()::get).toList();
        return new Plan("READY", null, "1", operation, metric.getLabel(), unit, fields, List.of());
    }

    /**
     * 为已编译的物理列提供独立发布的业务名和输入单位。
     */
    private void measuredColumn(Basis basis, String id, String name, String unit) {
        var content = JsonMapper.builder().build().createObjectNode();
        content.put("businessName", name).put("unit", unit);
        basis.facts()
                .put(
                        "COLUMN:" + id,
                        new GovernanceFactVO(
                                new GovernanceTargetVO("1", "COLUMN", id), id, 1, "1", name, content, List.of()));
    }

    /**
     * 明确指定加权均值并能确认量纲时接受分子简写，展示与 SQL 保持完整的已发布定义。
     */
    @Test
    void permitsOnlyVerifiedWeightedUnitShorthand() {
        var basis = orderBasis();
        var ratio = calculation(basis, "SUM(orders.amount)/SUM(orders.quantity)", "SUM_RATIO", "千瓦时/吨", "13", "102");
        var question = "核算指标，按实际生产的产量加权，单位千瓦时。";
        var goal = new QueryGoal(ratio.metric(), null, null, null, "产量");
        var compiled = new QuerySql().compile(basis, QueryCalculation.check(question, ratio, false), true, "sales");
        var chosen = new QueryCandidate(ratio, basis, compiled, false, null, null);
        // 依次补齐分母、分子，再核对分母的计量尺度。
        assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(question, chosen, goal))
                .isInstanceOf(QueryFailure.class);
        measuredColumn(basis, "102", "成品产量", "千克");
        assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(question, chosen, goal))
                .isInstanceOf(QueryFailure.class);
        measuredColumn(basis, "13", "用电量", "千瓦时");
        assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(question, chosen, goal))
                .isInstanceOf(QueryFailure.class);
        measuredColumn(basis, "102", "成品产量", "");
        assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(question, chosen, goal))
                .isInstanceOf(QueryFailure.class);
        measuredColumn(basis, "102", "成品产量", "吨");
        QueryMetricOutput.checkFixedUnit(question, chosen, goal);
        // 即使输出单位完全一致，明确要求的权重也不能由另一列代替。
        measuredColumn(basis, "17", "时长", "吨");
        assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(
                        "核算指标，按时长加权，单位千瓦时/吨。", chosen, new QueryGoal(ratio.metric(), null, null, null, "时长")))
                .isInstanceOf(QueryFailure.class);
        // 同一权重的原文修饰语不能改变已确认的分母与量纲。
        QueryMetricOutput.checkFixedUnit(question, chosen, new QueryGoal(ratio.metric(), null, null, null, "实际生产的产量"));
        QueryMetricOutput.checkFixedUnit("核算指标，按产量加权，单位千瓦时。", chosen, goal);
        QueryMetricOutput.checkFixedUnit("核算指标，单位千瓦时每吨。", chosen, null);
        assertThat(chosen.compiled().unit()).isEqualTo("千瓦时/吨");
        // 错误的量级、其他权重、缺少原话或有冲突的指令不能借简写绕过校验。
        for (var wrong : List.of(
                "核算指标，按产量加权，单位瓦时。",
                "核算指标，按产量加权，单位千瓦时/台。",
                "核算指标，按产量加权，单位千瓦时，单位千瓦时/人。",
                "核算指标，按时长加权，单位千瓦时。",
                "核算指标，按原料产量加权，单位千瓦时。",
                "核算指标，按产量加权，按时长加权，单位千瓦时。",
                "核算指标，单位千瓦时。",
                "另一项均值，按产量加权，单位千瓦时。")) {
            assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(wrong, chosen, goal))
                    .isInstanceOf(QueryFailure.class);
        }
        for (var missing : List.of(
                new QueryGoal(null, null, null, null, "产量"),
                new QueryGoal("其他均值", null, null, null, "产量"),
                new QueryGoal(ratio.metric(), null, null, null, null),
                new QueryGoal(ratio.metric(), null, null, null, "量"))) {
            // 缺失的原话角色不能由结果反推。
            assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(question, chosen, missing))
                    .isInstanceOf(QueryFailure.class);
        }
        measuredColumn(basis, "17", "半成品产量", "吨");
        assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(question, chosen, goal))
                .isInstanceOf(QueryFailure.class);
        // 普通乘积不适用，即使用户写出了加权两字。
        var product = calculation(basis, "SUM(orders.price * orders.quantity)", "SUM_PRODUCT", "千瓦时/吨", "101", "102");
        var other = new QueryCandidate(
                product, basis, new QuerySql().compile(basis, product, true, "sales"), false, null, null);
        assertThatThrownBy(() -> QueryMetricOutput.checkFixedUnit(question, other, goal))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 提交给模型的字段和最终编译依据必须同序；缺少去重键时不发布可执行的提议依据。
     */
    @Test
    void projectsOnlyConfirmedOperationsIntoPlanningEvidence() {
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        var data = orderBasis();
        var basis = new Basis(null, binding, 0, "统计口径", data.tables(), data.fields(), data.facts(), data.labels());
        var mapper = JsonMapper.builder().build();
        var standard = basis.snippet().getMetrics().get(0).getMetricRules();
        assertThat(mapper.writeValueAsString(standard)).doesNotContain("operation", "fields");
        // 非受控表达式不能获得可复制的运算，已有的必要范围仍须传给复核节点。
        var content = (ObjectNode) basis.facts().get("80").getContent();
        content.put("rule", "AVG(orders.amount)");
        ((ObjectNode) content.path("metricRules"))
                .putArray("requiredFilterFieldIds")
                .add("18");
        basis.facts().get("80").setDependencies(List.of(new GovernanceTargetVO("1", "COLUMN", "18")));
        var unsupported = basis.snippet().getMetrics().get(0).getMetricRules();
        assertThat(unsupported.operation()).isNull();
        assertThat(unsupported.fields()).isEmpty();
        assertThat(unsupported.requiredFilters()).containsExactly(basis.fields().get("18"));
        ((ObjectNode) content.path("metricRules")).remove("requiredFilterFieldIds");

        // 计划中按度量、去重键排列，不让模型把去重键当成求和权重。
        var plan = calculation(
                basis, "SUM(orders.amount)/COUNT(DISTINCT orders.order_id)", "SUM_PER_DISTINCT", "元/笔", "13", "103");
        var rules = basis.snippet().getMetrics().get(0).getMetricRules();
        assertThat(rules.operation()).isEqualTo(plan.operation());
        assertThat(rules.fields()).isEqualTo(plan.fields());
        assertThat(new QuerySql().compile(basis, plan, true, "sales").projection())
                .isEqualTo(rules.fields());
        var fact = basis.facts().get("80");
        fact.setDependencies(List.of(new GovernanceTargetVO("1", "COLUMN", "13")));
        assertThat(basis.snippet().getMetrics().get(0).getMetricRules()).isNull();
    }

    /**
     * 去重分母只从唯一确认公式恢复。不得纠正其他列、其他运算或没有依据的提议。
     */
    @Test
    void usesConfirmedDenominatorForAnExactPair() {
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        var data = orderBasis();
        var basis = new Basis(null, binding, 0, "任务均值", data.tables(), data.fields(), data.facts(), data.labels());
        var approved = calculation(
                basis, "SUM(orders.amount)/COUNT(DISTINCT orders.order_id)", "SUM_PER_DISTINCT", "元/笔", "13", "103");
        var proposal = new Plan(
                "READY", null, "1", "SUM_RATIO", approved.metric(), approved.unit(), approved.fields(), List.of());
        var sql = new QuerySql();
        var candidates = List.of(basis);
        assertThat(sql.completeMetricFields(proposal, candidates)).isEqualTo(approved);
        var reversed = new Plan(
                "READY",
                null,
                "1",
                "SUM_RATIO",
                approved.metric(),
                approved.unit(),
                List.of(approved.fields().get(1), approved.fields().get(0)),
                List.of());
        assertThat(sql.completeMetricFields(reversed, candidates)).isSameAs(reversed);
        var weighted = calculation(basis, "SUM(orders.amount)/SUM(orders.quantity)", "SUM_RATIO", "元/件", "13", "102");
        assertThat(sql.completeMetricFields(proposal, candidates)).isSameAs(proposal);
        assertThat(sql.completeMetricFields(weighted, candidates)).isSameAs(weighted);
        var omitted =
                new Plan("READY", null, "1", "SUM_RATIO", weighted.metric(), weighted.unit(), List.of(), List.of());
        assertThat(sql.completeMetricFields(omitted, candidates)).isEqualTo(weighted);
        // 旧提议完全没有列也可按确切运算恢复，但任意文本公式不能作为修复依据。
        var missing = new Plan("READY", null, "1", "SUM_RATIO", weighted.metric(), weighted.unit(), null, List.of());
        assertThat(sql.completeMetricFields(missing, candidates)).isEqualTo(weighted);
        ((ObjectNode) basis.facts().get("80").getContent()).put("rule", "AVG(orders.amount)");
        assertThat(sql.completeMetricFields(proposal, candidates)).isSameAs(proposal);
    }

    /**
     * 两种方言都在关联后按行相乘、按汇总量相除，不允许颠倒输入或复用未确认的物理列。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bindsOrderedCompositeInputs(boolean mysql) {
        var basis = orderBasis();
        var compiler = new QuerySql();
        var product = calculation(basis, "SUM(orders.price * orders.quantity)", "SUM_PRODUCT", "元", "101", "102");
        assertThat(QueryCalculation.check("单价乘以数量再汇总", product, false)).isSameAs(product);
        var compiled = compiler.compile(basis, product, mysql, "sales");
        assertThat(compiled.sql()).contains("SUM(1.0 * ", "price", " * t0.", "quantity");
        assertThat(compiled.projection()).isEqualTo(product.fields());
        var metric = basis.facts().get("80");
        metric.setDependencies(List.of(new GovernanceTargetVO("1", "COLUMN", "101")));
        assertThatThrownBy(() -> compiler.compile(basis, product, mysql, "sales"))
                .isInstanceOf(QueryFailure.class);

        metric.setDependencies(null);
        assertThatThrownBy(() -> compiler.compile(basis, product, mysql, "sales"))
                .isInstanceOf(QueryFailure.class);

        // 比值保留两位，零分母交给数据库返回空值。
        var ratio = calculation(basis, "SUM(orders.amount)/SUM(orders.gross_amount)", "SUM_RATIO", "倍", "13", "17");
        assertThat(QueryCalculation.check("两个总额相除", ratio, false)).isSameAs(ratio);
        assertThat(compiler.compile(basis, ratio, mysql, "sales").sql())
                .contains("ROUND(", "NULLIF(CAST(SUM(", ", 0), 2)");
        var reversed = new Plan(
                "READY",
                null,
                "1",
                ratio.operation(),
                ratio.metric(),
                "倍",
                List.of(ratio.fields().get(1), ratio.fields().get(0)),
                List.of());
        assertThatThrownBy(() -> compiler.compile(basis, reversed, mysql, "sales"))
                .isInstanceOf(QueryFailure.class);
        var unnamed = new Plan("READY", null, "1", ratio.operation(), null, "倍", ratio.fields(), List.of());
        assertThatThrownBy(() -> compiler.compile(basis, unnamed, mysql, "sales"))
                .isInstanceOf(QueryFailure.class);
        var invalid = calculation(basis, "SUM(orders.amount * orders.payment_state)", "SUM_PRODUCT", "元", "13", "18");
        assertThatThrownBy(() -> compiler.compile(basis, invalid, mysql, "sales"))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 从去重对象接入明细，只有明细一侧的度量可直接累加。反向汇总会重复计入主记录。
     */
    @Test
    void checksGrainOnEverySummedOperand() {
        var compiler = new QuerySql();
        var basis = orderBasis(
                relation("81", """
                {"pairs":[{"left":"14","right":"31"}]}
                """));
        var plan = calculation(
                basis, "SUM(orders.amount)/COUNT(DISTINCT region.id)", "SUM_PER_DISTINCT", "元/区", "13", "31");
        assertThat(QueryCalculation.check("平均每区的金额", plan, false)).isSameAs(plan);
        var result = compiler.compile(basis, plan, true, "sales");
        assertThat(result.sql())
                .contains(
                        "FROM `sales`.`region` t1 LEFT JOIN `sales`.`orders` t0",
                        "CASE WHEN t1.`id` IS NOT NULL THEN t0.`amount` END",
                        "NULLIF(COUNT(DISTINCT t1.`id`), 0)");
        var wrong = calculation(
                basis, "SUM(region.budget)/COUNT(DISTINCT orders.outlet_id)", "SUM_PER_DISTINCT", "元/组", "33", "11");
        assertThatThrownBy(() -> compiler.compile(basis, wrong, true, "sales")).isInstanceOf(QueryFailure.class);
        var multiplied = calculation(basis, "SUM(orders.amount * region.rate)", "SUM_PRODUCT", "元", "13", "34");
        assertThatThrownBy(() -> compiler.compile(basis, multiplied, true, "sales"))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 分子用治理编码绑定一次，外层只保留真正的总体限制。改值、排除和独立用户限定仍须拒绝。
     */
    @Test
    void separatesApprovedSubsetFromOuterFilters() {
        var basis = orderBasis();
        var sql = new QuerySql();
        var formula = "COUNT(DISTINCT CASE WHEN orders.payment_state='VOID' THEN orders.order_id END)"
                + "/COUNT(DISTINCT orders.order_id)";
        var share = calculation(basis, formula, "COUNT_SHARE", "%", "103", "18");
        var field = share.fields().get(1);
        var repeated = new Condition(field, "VOID");
        var site = new Condition(basis.fields().get("15"), "东区");
        var question = "东区所有任务中，后来撤销的占几成？";
        var goal = new QueryGoal(null, null, null, "后来撤销的", null);
        var plan = QueryCalculation.check(question, sql.withTime(share, List.of(repeated, site), null), false);
        assertThat(sql.separateSubset(basis, plan, question, goal)).isSameAs(plan);
        // 只有同版字段的取值含义可以连接原文与公式的分子。
        var fact = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "18"),
                "18",
                1,
                "1",
                "状态",
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
                {"valueMappings":[{"code":"VOID","meaning":"撤销","queryAliases":"后来撤销的"}]}
                """),
                List.of());
        basis.facts().put("COLUMN:18", fact);
        var current = sql.separateSubset(basis, plan, question, goal);
        assertThat(current.filters()).containsExactly(site);
        // 实际执行门禁独立于去除重复条件。无外层筛选时也必须证明问的就是公式中的分子。
        sql.requireShareEvidence(basis, current, question, goal);
        sql.requireShareEvidence(basis, current, share.metric(), null);
        assertThat(sql.separateSubset(
                                basis, plan, share.metric(), new QueryGoal(share.metric(), null, null, null, null))
                        .filters())
                .containsExactly(site);
        for (String state : List.of("未撤销", "尚未撤销的", "撤销和完成")) {
            // 分子状态必须整体命中，不能把排除或并列关系截成某一个正向状态。
            var requested = new QueryGoal(null, null, null, state, null);
            assertThatThrownBy(() -> sql.requireShareEvidence(basis, share, state + "占几成", requested))
                    .isInstanceOf(QueryFailure.class);
        }
        // 即使理解只回传一个肯定状态，也要阻断另一项同列取值与公式冲突的占比。
        ((ObjectNode) fact.getContent())
                .withArray("valueMappings")
                .addObject()
                .put("code", "DONE")
                .put("meaning", "完成");
        var truncated = new QueryGoal(null, null, null, "撤销", null);
        assertThatThrownBy(() -> sql.requireShareEvidence(basis, share, "撤销和完成的合计占几成", truncated))
                .isInstanceOf(QueryFailure.class);
        var another = "所有任务中已归档的比例";
        for (var unproven : List.of(
                new QueryGoal("已归档的比例", null, null, null, null),
                new QueryGoal(null, null, null, "已归档", null),
                new QueryGoal(null, null, null, "撤销", null))) {
            // 错码、缺分子、伪造原文均不可依靠语义复核放行。
            assertThatThrownBy(() -> sql.requireShareEvidence(basis, share, another, unproven))
                    .isInstanceOf(QueryFailure.class);
        }
        assertThatThrownBy(() -> sql.requireShareEvidence(basis, share, another, null))
                .isInstanceOf(QueryFailure.class);
        var restrictedPopulation = new QueryGoal(null, null, null, "撤销", null, null, null, "撤销的任务", null, null, null);
        assertThatThrownBy(() -> sql.requireShareEvidence(basis, share, "撤销的任务中撤销比例", restrictedPopulation))
                .isInstanceOf(QueryFailure.class);
        var compiled = sql.compile(basis, current, true, "sales");
        assertThat(compiled.unit()).isEqualTo("成");
        assertThat(compiled.parameters()).containsExactly("VOID", "东区");
        assertThat(compiled.sql()).contains(" * 10.0", "WHERE t0.`outlet_label` = ?");
        // 代码原值与确认映射等效；没有分子、没有来源原文时不能消除任何条件。
        var code = new QueryGoal(null, null, null, "VOID", null);
        assertThat(sql.separateSubset(basis, plan, "VOID 占比多少", code).filters()).containsExactly(site);
        assertThat(sql.separateSubset(basis, plan, question, null)).isSameAs(plan);
        assertThat(sql.separateSubset(basis, plan, question, code)).isSameAs(plan);
        assertThat(sql.separateSubset(basis, plan, question, new QueryGoal(null, null, null, null, null)))
                .isSameAs(plan);
        var bad = new Plan("READY", null, "1", share.operation(), share.metric(), "%", share.fields(), null);
        assertThat(sql.separateSubset(basis, bad, question, goal)).isSameAs(bad);
        for (var opposite : List.of(new Condition(field, "OTHER"), new Condition(field, "VOID", true))) {
            // 改变分子或改为排除都不能生成放宽后的查询。
            var conflict = sql.withTime(plan, List.of(opposite), null);
            assertThatThrownBy(() -> sql.separateSubset(basis, conflict, question, goal))
                    .isInstanceOf(QueryFailure.class);
        }
        // 独立提出的状态限制仍会再次作用，不能悄悄改变分母。
        var user = QueryRequestedScope.resolve(
                List.of(basis),
                plan,
                List.of(new QueryProtocol.RequestedTerm("只看撤销", "撤销", null, "INCLUDE")),
                "只看撤销",
                null,
                (source, column, l, r) -> l.equals(r));
        var narrowed = user.apply(sql, basis, current);
        assertThatThrownBy(() -> sql.compile(basis, narrowed, true, "sales")).isInstanceOf(QueryFailure.class);
    }

    /**
     * 按条件去重时，分子条件、公共筛选、排序中的分子和截取数按 SQL 顺序参数化。
     */
    @Test
    void isolatesSubsetAndConvertsDisplayScale() {
        var basis = orderBasis();
        var compiler = new QuerySql();
        var rule = "COUNT(DISTINCT CASE WHEN orders.payment_state='VOID' THEN orders.order_id END)"
                + "/COUNT(DISTINCT orders.order_id)";
        var share = calculation(basis, rule, "COUNT_SHARE", "%", "103", "18");
        var percent = compiler.compile(basis, QueryCalculation.check("异常占百分之几", share, false), false, "sales");
        assertThat(percent.sql())
                .contains("COUNT(DISTINCT CASE WHEN", " = ? THEN ", " * 100.0", "NULLIF(COUNT(DISTINCT")
                .doesNotContain("VOID", " WHERE ");
        assertThat(percent.parameters()).containsExactly("VOID");
        assertThat(percent.usage().objects().get(0).columns())
                .contains(new QueryUsage.ColumnRef("18", "18", List.of("COMPUTE", "FILTER", "SHARE_SUBSET")));
        var tenth = QueryCalculation.check("异常占几成", share, false);
        assertThat(QueryCalculation.check("占多少成", tenth, false)).isSameAs(tenth);
        assertThatThrownBy(() -> QueryCalculation.check("占比多少", tenth, false)).isInstanceOf(QueryFailure.class);
        var group = new Grouping(basis.fields().get("15"), "DESC", 3);
        var ranked = new Plan(
                "READY",
                null,
                "1",
                share.operation(),
                share.metric(),
                tenth.unit(),
                share.fields(),
                List.of(new Condition(basis.fields().get("19"), "USD")),
                null,
                group);
        var compiled = compiler.compile(basis, ranked, true, "sales");
        assertThat(compiled.unit()).isEqualTo("成");
        assertThat(compiled.sql())
                .contains(" * 10.0", "WHERE t0.`currency_code` = ?", "LIMIT ?")
                .doesNotContain("VOID");
        assertThat(compiled.parameters()).containsExactly("VOID", "USD", "VOID", 3);

        // 切换到不同的分子条件时，两份发布不能视为等价。
        var other = orderBasis();
        var alternative = calculation(other, rule.replace("VOID", "OPEN"), "COUNT_SHARE", "%", "103", "18");
        var left = new QueryCandidate(share, basis, percent, false, null, null);
        var right = new QueryCandidate(
                alternative, other, compiler.compile(other, alternative, false, "sales"), false, null, null);
        assertThat(left.sameOutcome(right, (source, field, first, second) -> true))
                .isFalse();
        var subset = share.fields().get(1);
        var narrowed = new Plan(
                "READY",
                null,
                "1",
                share.operation(),
                share.metric(),
                "%",
                share.fields(),
                List.of(new Condition(subset, "VOID")));
        assertThatThrownBy(() -> compiler.compile(basis, narrowed, true, "sales"))
                .isInstanceOf(QueryFailure.class);
        var split = new Plan(
                "READY",
                null,
                "1",
                share.operation(),
                share.metric(),
                "%",
                share.fields(),
                List.of(),
                null,
                new Grouping(subset, null, null));
        assertThatThrownBy(() -> compiler.compile(basis, split, true, "sales")).isInstanceOf(QueryFailure.class);
    }

    /**
     * 列举分组成员时只查指定值，不把同列等值条件相与，也不放宽其他维度或排除条件。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restrictsGroupedMembersWithTypedParameters(boolean mysql) {
        var basis = orderBasis();
        var amount = basis.fields().get("13");
        var group = basis.fields().get("15");
        var conditions = List.of(
                new Condition(group, "WEST"),
                new Condition(group, "EAST"),
                new Condition(group, "NORTH", true),
                new Condition(basis.fields().get("18"), "DONE"));
        var plan = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                List.of(amount),
                conditions,
                null,
                new Grouping(group, "ASC", 3));
        var compiled = new QuerySql().compile(basis, plan, mysql, "sales");
        assertThat(compiled.sql())
                .contains(" IN (?, ?)", " <> ?", " = ?", "GROUP BY")
                .doesNotContain("WEST", "EAST");
        assertThat(compiled.parameters()).containsExactly("EAST", "WEST", "NORTH", "DONE", 3);

        // 只有重复等值、没有名单依据时保持交集，不把任意模型条件放宽为并集。
        var single = new Plan("READY", null, "1", "SUM", "订单金额", null, List.of(amount), conditions);
        assertThat(new QuerySql().compile(basis, single, mysql, "sales").sql()).doesNotContain(" IN (");
    }

    /**
     * 无分组的名单合计只合并用户确定的同列成员，排除项和其他列仍独立生效。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sumsOnlyTheVerifiedMembers(boolean mysql) {
        var basis = orderBasis();
        var amount = basis.fields().get("13");
        var group = basis.fields().get("15");
        var filters = List.of(
                new Condition(group, "WEST", null, true),
                new Condition(group, "EAST", null, true),
                new Condition(group, "NORTH", true),
                new Condition(basis.fields().get("18"), "DONE"));
        var plan = new Plan("READY", null, "1", "SUM", "订单金额", null, List.of(amount), filters);
        var compiled = new QuerySql().compile(basis, plan, mysql, "sales");
        assertThat(compiled.sql())
                .contains(" IN (?, ?)", " <> ?", " = ?")
                .doesNotContain("GROUP BY", "LIMIT", "WEST", "EAST");
        assertThat(compiled.parameters()).containsExactly("EAST", "WEST", "NORTH", "DONE");
        // 模型无权给未验证提议设置名单标记。
        assertThatThrownBy(() -> QuerySql.normalize(plan)).isInstanceOf(QueryFailure.class);
    }

    /**
     * 使用已确认的维度列编译聚合，校验方言、参数顺序和结果投影。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void groupsAndRanksAnApprovedBusinessDimension(boolean mysql) {
        var basis = orderBasis();
        var amount = new Field("orders", "amount");
        var dimension = new Field("orders", "outlet_label");
        var compiler = new QuerySql();
        var proposal = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                List.of(amount),
                List.of(),
                null,
                new Grouping(dimension, "DESC", 5));
        var plan = compiler.withTime(proposal, List.of(), null);
        var compiled = compiler.compile(basis, plan, mysql, "sales");
        var quoted = mysql ? "t0.`outlet_label`" : "t0.\"outlet_label\"";
        assertThat(compiled.sql()).contains("GROUP BY " + quoted).endsWith("2 DESC, 1 ASC LIMIT ?");
        assertThat(compiled.parameters()).containsExactly(5);
        assertThat(compiled.scope()).contains("按各组分别统计").doesNotContain("订单金额合计");
        assertThat(compiled.columns())
                .containsExactly(new QueryColumnVO("dimension", "outlet_label"), new QueryColumnVO("value", "订单金额"));
        assertThat(compiled.projection()).contains(dimension);
        assertThat(plan.grouping()).isEqualTo(proposal.grouping());
    }

    /**
     * 分组须来自本版依据，排序和上限不接受模型自由文本或越界值。
     */
    @ParameterizedTest
    @MethodSource("invalidRankings")
    void rejectsUnconfirmedGroupingOrUnboundedRanking(Grouping grouping) {
        var basis = orderBasis();
        var amount = new Field("orders", "amount");
        var compiler = new QuerySql();

        // 校验必须在可派发 SQL 生成之前完成。
        var plan = new Plan("READY", null, "1", "SUM", "订单金额", null, List.of(amount), List.of(), null, grouping);
        assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales")).isInstanceOf(QueryFailure.class);
    }

    /**
     * 独立复核字段确认、排序方向及最大行数限制。
     */
    static Stream<Grouping> invalidRankings() {
        var dimension = new Field("orders", "outlet_label");
        return Stream.of(
                new Grouping(new Field("orders", "unconfirmed"), "DESC", 5),
                new Grouping(dimension, "OTHER", 5),
                new Grouping(dimension, null, 5),
                new Grouping(dimension, "DESC", QueryJdbc.MAX_RESULT_ROWS + 1));
    }

    /**
     * 双列提议只有匹配已确认的相减公式才可以绑定并生成 SQL。
     */
    @Test
    void normalizesAndCompilesVerifiedDifference() {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var proposal = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "日末可售量",
                "箱",
                List.of(stock, locked),
                List.of(new Condition(date, "2026-11-20")));
        var metricBody = JsonMapper.builder()
                .build()
                .readTree(
                        """
                {"rule":"SUM(stock_snapshot.on_hand - stock_snapshot.locked)",
                 "meaning":"实际在库扣除锁定。","usage":"不计在途。",
                 "metricRules":{"dateMode":"NONE","fixedFilters":[],"unitMode":"FIXED","unit":"箱"}}
                """);
        var metric = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "8"), "9", 1, "10", "日末可售量", metricBody, List.of());
        var plan = QuerySql.normalize(proposal);
        var result = new QuerySql().compile(basis("TABLE", stock, locked, date, metric), plan, true, "warehouse");
        assertThat(result.sql())
                .isEqualTo(
                        "SELECT SUM(t0.`on_hand` - t0.`locked`) FROM `warehouse`.`stock_snapshot` t0 WHERE t0.`business_date` = ?");
        assertThat(result.parameters()).containsExactly(LocalDate.of(2026, 11, 20));
        assertThat(result.scope()).contains("2026-11-20", "不计在途");
        assertThat(result.unit()).isEqualTo("箱");
        // 使用证据应来自最终表达式和实际筛选，保留确切列修订。
        var usage = result.usage();
        assertThat(usage.objects())
                .containsExactly(new QueryUsage.ObjectRef(
                        "1",
                        1,
                        "10",
                        List.of(
                                new QueryUsage.ColumnRef("8", "9", List.of("COMPUTE")),
                                new QueryUsage.ColumnRef("10", "11", List.of("COMPUTE")),
                                new QueryUsage.ColumnRef("6", "7", List.of("FILTER")))));
        assertThat(usage.facts()).containsExactly(new QueryUsage.FactRef("METRIC", "1", "8", "9"));
        assertThatThrownBy(() ->
                        new QuerySql().compile(basis("VIEW", stock, locked, date, metric), plan, true, "warehouse"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("OUT_OF_SCOPE");
    }

    /**
     * 相同等值条件调整顺序或小数写法后，使用同样的 SQL 与实际绑定值。
     */
    @Test
    void normalizesEquivalentSqlParameters() {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var context = basis("TABLE", stock, locked, date, null);
        var compiler = new QuerySql();
        var first = new Plan(
                "READY",
                null,
                "1",
                "VALUES",
                null,
                null,
                List.of(stock),
                List.of(new Condition(stock, "20.00"), new Condition(date, "2026-11-20")));
        var second = new Plan(
                "READY",
                null,
                "1",
                "VALUES",
                null,
                null,
                List.of(stock),
                List.of(new Condition(date, "2026-11-20"), new Condition(stock, "20")));

        var a = compiler.compile(context, first, true, "warehouse");
        var b = compiler.compile(context, second, true, "warehouse");
        assertThat(a.sql()).isEqualTo(b.sql());
        assertThat(a.parameters()).isEqualTo(b.parameters());
    }

    /**
     * 类型错误或过大的数量级都必须在 JDBC 许可前识别。
     */
    @ParameterizedTest
    @ValueSource(strings = {"SKU-1001", "1e200"})
    void detectsIncompatibleNumericParameters(String value) {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var plan = new Plan(
                "READY", null, "1", "VALUES", null, null, List.of(stock), List.of(new Condition(stock, value)));

        assertThatThrownBy(() ->
                        new QuerySql().compile(basis("TABLE", stock, locked, date, null), plan, true, "warehouse"))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.parameterMismatch())
                        .isTrue());
    }

    /**
     * 业务日默认从原请求锚点取值，显式时间和不同统计口径仍独立。
     */
    @Test
    void usesCurrentBusinessDayForPointAndSevenDaysForTrend() {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var definition = JsonMapper.builder()
                .build()
                .readTree(
                        """
                {"rule":"SUM(stock_snapshot.on_hand - stock_snapshot.locked)",
                 "meaning":"实际在库扣除锁定。","usage":"按业务日期统计。",
                 "metricRules":{"dateMode":"BUSINESS_DAY","dateFieldId":"6","fixedFilters":[],"unitMode":"NONE"}}
                """);
        var fact = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "8"),
                "9",
                1,
                "10",
                "日末可售量",
                definition,
                List.of(new GovernanceTargetVO("1", "COLUMN", "6")));
        var evidence = basis("TABLE", stock, locked, date, fact);
        var compiler = new QuerySql();
        var today = LocalDate.of(2026, 11, 22);
        var point = new Plan("READY", null, "1", "SUM_DIFFERENCE", "日末可售量", null, List.of(stock, locked), List.of());
        var implicit = compiler.resolveTime(evidence, point, today, "SKU-1001 可售库存有多少？", false);
        var one = compiler.compile(evidence, implicit, true, "warehouse");
        assertThat(one.parameters()).containsExactly(today);
        assertThat(one.scope()).contains("默认当前业务日");
        assertThat(one.series()).isNull();

        var requested = new Plan(
                "READY",
                null,
                "1",
                "SUM_DIFFERENCE",
                "日末可售量",
                null,
                List.of(stock, locked),
                List.of(),
                new TimeSelection(date, "TREND", "2026-11-14", "2026-11-20", false));
        var trend = compiler.resolveTime(evidence, requested, today, "看 SKU-1001 的库存每日趋势", false);
        var chart = compiler.compile(evidence, trend, true, "warehouse");
        assertThat(chart.parameters()).containsExactly(today.minusDays(6), today);
        assertThat(chart.sql()).contains("BETWEEN ? AND ?", "GROUP BY", "ORDER BY");
        assertThat(chart.series().getStart()).isEqualTo("2026-11-16");

        var specified = new Plan(
                "READY",
                null,
                "1",
                "SUM_DIFFERENCE",
                "日末可售量",
                null,
                List.of(stock, locked),
                List.of(new Condition(date, "2026-11-20")));
        var dateFromUser = compiler.resolveTime(evidence, specified, today, "只查 2026-11-20 日末库存", false);
        var exact = compiler.compile(evidence, dateFromUser, true, "warehouse");
        assertThat(exact.parameters()).containsExactly(LocalDate.of(2026, 11, 20));

        // 单个完整日期也约束没有历史依赖的计划，不能沿用模型旧值。
        var corrected = compiler.resolveTime(evidence, specified, today, "只查 2026-11-19 日末库存", false);
        assertThat(compiler.compile(evidence, corrected, true, "warehouse").parameters())
                .containsExactly(LocalDate.of(2026, 11, 19));

        // SSE 或模型节点重用旧提议时，样例中的日期仍无法变成查询条件。
        var namesOnly = compiler.resolveTime(evidence, specified, today, "原味燕麦奶 1 L 的可售库存是多少箱？", false);
        assertThat(compiler.compile(evidence, namesOnly, true, "warehouse").parameters())
                .containsExactly(today);
        var reused = compiler.resolveTime(evidence, specified, today, "沿用刚才的日期，查可售库存", true);
        assertThat(compiler.compile(evidence, reused, true, "warehouse").parameters())
                .containsExactly(LocalDate.of(2026, 11, 20));
        var relative = compiler.resolveTime(evidence, specified, today, "上周五的可售库存还有多少？", false);
        assertThat(compiler.compile(evidence, relative, true, "warehouse").parameters())
                .containsExactly(LocalDate.of(2026, 11, 13));
    }

    /**
     * 整月实收使用带符号的已确认金额和自然月范围，不引入用户未提出的互斥值。
     */
    @Test
    void totalsNaturalMonthWithoutInventedFilters() {
        var amount = new Field("stock_snapshot", "on_hand");
        var flow = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var content = JsonMapper.builder()
                .build()
                .readTree(
                        """
                {"rule":"SUM(stock_snapshot.on_hand)",
                 "metricRules":{"dateMode":"BUSINESS_DAY","dateFieldId":"6","fixedFilters":[],"unitMode":"FIXED","unit":"元"}}
                """);
        var fact = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "8"),
                "9",
                1,
                "10",
                "净实收",
                content,
                List.of(new GovernanceTargetVO("1", "COLUMN", "6")));
        var basis = basis("TABLE", amount, flow, date, fact);
        var sql = new QuerySql();
        var anchor = LocalDate.of(2026, 12, 6);
        var question = "上个月合计收了多少钱？";
        var proposal = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "净实收",
                null,
                List.of(amount),
                List.of(new Condition(flow, "PAYMENT"), new Condition(flow, "REFUND")),
                new TimeSelection(date, "TREND", "2026-10-01", "2026-10-31", false));
        var grounded = sql.groundIndependentFilters(basis, proposal, question, anchor);
        var resolved = sql.resolveTime(basis, grounded, anchor, question, false);
        var aggregate = sql.compile(basis, resolved, true, "warehouse");
        // 月初和月末不能同时作为两个等值条件。度量中的方向词不改变已确认的整月。
        var adjusted = "上个月各区域在结算之后的净实收合计";
        var duplicateDates = sql.withTime(
                grounded,
                List.of(new Condition(date, "2026-11-01"), new Condition(date, "2026-11-30")),
                new TimeSelection(date, "RANGE", "2026-11-01", "2026-11-30", false));
        assertThatThrownBy(() -> sql.resolveTime(basis, duplicateDates, anchor, adjusted, false))
                .isInstanceOf(QueryFailure.class);
        var verified = new QueryDates.DateSelection(null, null, QueryDates.requestedMonth(adjusted, anchor, "结算之后"));
        var wholeMonth = sql.resolveTimeWithDates(basis, duplicateDates, anchor, adjusted, false, verified);
        assertThat(wholeMonth.filters()).isEmpty();
        assertThat(sql.compile(basis, wholeMonth, true, "warehouse").parameters())
                .containsExactly(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30));
        // 明确的整月排行不会因模型遗漏 RANGE 丢失分组或退化为每日趋势。
        var ranked = new Plan(
                "READY", null, "1", "SUM", "净实收", "元", List.of(amount), List.of(), null, new Grouping(flow, "DESC", 5));
        var rankedMonth = sql.resolveTime(basis, ranked, anchor, "2026年11月净实收排在最前面的五个区域", false);
        assertThat(rankedMonth.time().mode()).isEqualTo("RANGE");
        var ranking = sql.compile(basis, rankedMonth, true, "warehouse");
        assertThat(ranking.parameters()).containsExactly(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), 5);
        assertThat(ranking.sql()).contains("GROUP BY").endsWith("2 DESC, 1 ASC LIMIT ?");
        assertThat(aggregate.parameters()).containsExactly(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30));
        assertThat(aggregate.sql()).contains("BETWEEN ? AND ?").doesNotContain("GROUP BY", "`locked`");
        assertThat(aggregate.series()).isNull();
        var current = sql.resolveTime(basis, grounded, anchor, "本月合计收了多少钱？", false);
        assertThat(sql.compile(basis, current, true, "warehouse").parameters())
                .containsExactly(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));
        var daily = sql.resolveTime(basis, grounded, anchor, "上个月每日净实收走势", false);
        assertThat(sql.compile(basis, daily, true, "warehouse").sql()).contains("GROUP BY");

        // “每天合计”只合并同一天内的记录，不应变成整月一个值。
        var totalsByDay = sql.resolveTime(basis, grounded, anchor, "上个月每天合计多少？", false);
        assertThat(totalsByDay.time().mode()).isEqualTo("TREND");
        var window = new QueryDates.DateSelection(
                null, new QueryDates.DayRange(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 15)), null);
        for (var proposed : new String[] {null, "RANGE", "TREND"}) {
            // 同一时间范围内，明确逐日时按日期输出；未指定粒度时保留有效的趋势提议。
            var time = proposed == null ? null : new TimeSelection(date, proposed, null, null, false);
            var requested = sql.withTime(grounded, List.of(), time);
            for (var wording : List.of("2026年11月9日至15日净实收", "2026年11月9日至15日每天净实收")) {
                // 核对实际 SQL 的日期、参数和分组，防止仅修改摘要。
                var bound = sql.resolveTimeWithDates(basis, requested, anchor, wording, false, window);
                var actual = sql.compile(basis, bound, true, "warehouse");
                assertThat(actual.parameters())
                        .containsExactly(window.range().start(), window.range().end());
                assertThat(actual.sql().contains("GROUP BY"))
                        .isEqualTo(wording.contains("每天") || "TREND".equals(proposed));
            }
        }

        // 非相邻月份按两条完整窗口过滤，保持用户指定的倒向基准。
        var compared = sql.resolveTime(basis, grounded, anchor, "2026 年 11 月和 9 月的净实收分别是多少？以 11 月为基准。", false);
        for (boolean mysql : List.of(false, true)) {
            var grouped = sql.compile(basis, compared, mysql, "warehouse");
            assertThat(grouped.parameters())
                    .containsExactly(
                            LocalDate.of(2026, 11, 1),
                            LocalDate.of(2026, 11, 30),
                            "2026-11",
                            "2026-09",
                            LocalDate.of(2026, 11, 1),
                            LocalDate.of(2026, 11, 30),
                            LocalDate.of(2026, 9, 1),
                            LocalDate.of(2026, 9, 30));
            assertThat(grouped.sql()).contains("CASE WHEN", " OR ", "GROUP BY 1 ORDER BY 1");
            assertThat(grouped.columns())
                    .extracting(column -> column.getName())
                    .containsExactly("comparison_month", "value");
            assertThat(grouped.series()).isNull();
        }
    }

    /**
     * 结构化排行只按意图、发布和字段比较，不依赖原话能否被兼容正则识别。
     */
    @Test
    void validatesTheBoundRankWithoutRewritingIt() {
        var basis = orderBasis();
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(7L);
        var amount = new Field("orders", "amount");
        var product = new Field("orders", "outlet_label");
        var category = new Field("orders", "region_id");
        var published = new Basis(
                null,
                binding,
                0,
                "",
                basis.tables(),
                basis.fields(),
                Map.of(),
                Map.of(product, "商品名称", category, "品类名称", amount, "数量"));
        var candidates = List.of(published);
        var goal = new QueryGoal("销量", "商品", null, null, null, new Ranking("ASC", 5), null);
        var plan = new Plan(
                "READY",
                null,
                "7",
                "SUM",
                "销量",
                "件",
                List.of(amount),
                List.of(),
                null,
                new Grouping(product, "ASC", 5));
        assertThat(QueryRanking.matches(plan, goal, candidates)).isTrue();
        assertThat(QueryRanking.matches(plan, goal, List.of())).isFalse();
        var total = new Plan("READY", null, "7", "SUM", "销量", "件", List.of(amount), List.of());
        var none = new QueryGoal("销量", null, null, null, null, new Ranking("NONE", null), null);
        assertThat(QueryRanking.matches(total, none, candidates)).isTrue();
        assertThat(QueryRanking.matches(plan, none, candidates)).isFalse();
        assertThat(QueryRanking.matches(total, goal, candidates)).isFalse();
        for (var bad : List.of(
                new Grouping(category, "ASC", 5),
                new Grouping(product, "DESC", 5),
                new Grouping(product, "ASC", 4),
                new Grouping(product, null, null),
                new Grouping(new Field("orders", "missing"), "ASC", 5))) {
            // 维度、方向和数量任何一个缺失或冲突都不能依靠原话补救。
            var wrong = new Plan("READY", null, "7", "SUM", "销量", "件", List.of(amount), List.of(), null, bad);
            assertThat(QueryRanking.matches(wrong, goal, candidates)).isFalse();
        }
        when(binding.id()).thenReturn(8L);
        assertThat(QueryRanking.matches(plan, goal, candidates)).isFalse();
    }

    /**
     * 旧回执的排名对象由同版已确认别名定位，计算列只保留指标输入。
     */
    @Test
    void restoresNamedRankingUsingOnlyTheSelectedPublication() {
        var basis = orderBasis();
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(7L);
        var amount = new Field("orders", "amount");
        var product = new Field("orders", "outlet_label");
        var category = new Field("orders", "region_id");
        var name = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "15"),
                "15",
                1,
                "10",
                "商品名称",
                JsonMapper.builder().build().readTree("""
                {"queryAliases":"单品；产品"}
                """),
                List.of());
        var published = new Basis(
                null,
                binding,
                0,
                "",
                basis.tables(),
                basis.fields(),
                Map.of("COLUMN:15", name),
                Map.of(product, "商品名称", category, "商品品类", amount, "数量"));
        var missing = new Plan("READY", null, "7", "SUM", "销量", "件", List.of(amount), List.of());
        var candidates = List.of(published);
        // 原样明细与业务排名不能相互替代，原有分档的值仍需通过正常范围校验。
        var detail = new Plan("READY", null, "7", "VALUES", null, null, List.of(product), List.of());
        assertThat(QueryRanking.align(detail, "净销量前十的商品有哪些", candidates)).isNull();
        var band = new QuerySql().withTime(detail, List.of(new Condition(category, "TOP10")), null);
        assertThat(QueryRanking.align(band, "净销量前十的商品有哪些", candidates)).isSameAs(band);
        assertThat(QueryRanking.align(detail, "销量最高的五种单品", candidates)).isNull();
        for (var question : List.of("帮我找出2026年11月销量排在最前面的五种单品，附上卖出的件数。", "2026年11月销量最高的五种单品是什么？", "销量排名前 5 名的产品有哪些？")) {
            // 两种中文问法与数字名次使用同一个已确认列。
            var aligned = QueryRanking.align(missing, question, candidates);
            assertThat(aligned.grouping()).isEqualTo(new Grouping(product, "DESC", 5));
            assertThat(aligned.fields()).containsExactly(amount);
            assertThat(aligned.filters()).isEmpty();
        }
        assertThat(QueryRanking.align(missing, "2026年11月按已支付订单售出件数列出销量前三的商品品类", candidates)
                        .grouping())
                .isEqualTo(new Grouping(category, "DESC", 3));
        assertThat(QueryRanking.align(missing, "销量最低的十二种产品", candidates).grouping())
                .isEqualTo(new Grouping(product, "ASC", 12));
        assertThat(QueryRanking.align(missing, "从少到多取前二十种产品", candidates).grouping())
                .isEqualTo(new Grouping(product, "ASC", 20));
        assertThat(QueryRanking.align(missing, "最高的两种产品", candidates).grouping().limit())
                .isEqualTo(2);

        // 缺少原发布、维度有歧义、超限和多项排名都不能静默退化为总量。
        when(binding.id()).thenReturn(8L);
        assertThat(QueryRanking.align(missing, "销量最高的五种单品", candidates)).isNull();
        when(binding.id()).thenReturn(7L);
        for (var text : List.of("销量最高的三种规格", "销量最高的0种产品", "销量最高的2001种产品", "销量最高的三种产品，销量最低的两种产品")) {
            assertThat(QueryRanking.align(missing, text, candidates)).isNull();
        }
        for (var text : List.of("前一天", "前一个月", "前五个工作日", "查询设备编号")) {
            assertThat(QueryRanking.align(missing, text, candidates)).isSameAs(missing);
        }
        // 已给出分组列但遗漏方向或数量时，仅补全排名参数。
        var partial = new Plan(
                "READY",
                null,
                "7",
                "SUM",
                "销量",
                "件",
                List.of(amount),
                List.of(),
                null,
                new Grouping(product, null, null));
        assertThat(QueryRanking.align(partial, "销量最高的五种单品", candidates).grouping())
                .isEqualTo(new Grouping(product, "DESC", 5));
        // 已给出正式分组列但未匹配到简称，保留该列供同版公式与独立语义复核。
        assertThat(QueryRanking.align(partial, "销量最高的十个货品", candidates).grouping())
                .isEqualTo(new Grouping(product, "DESC", 10));
    }

    /**
     * 只有指定发布中的唯一指标可以补全字段，原有字段不参与补全。
     */
    @Test
    void leavesIncompletePlansUnchangedWhenMetricEvidenceIsUncertain() {
        var order = new Field("orders", "amount");
        var basis = orderBasis("TABLE");
        var selected = mock(Binding.class);
        when(selected.id()).thenReturn(6L);
        var other = mock(Binding.class);
        when(other.id()).thenReturn(7L);
        var first = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "80"),
                "81",
                1,
                "10",
                "订单金额",
                JsonMapper.builder().build().createObjectNode().put("rule", "SUM(orders.amount)"),
                List.of(new GovernanceTargetVO("1", "COLUMN", "13")));
        var duplicate = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "90"),
                "91",
                1,
                "10",
                "订单金额",
                JsonMapper.builder().build().createObjectNode().put("rule", "SUM(orders.gross_amount)"),
                List.of(new GovernanceTargetVO("1", "COLUMN", "17")));
        var ambiguous = new Basis(
                null,
                selected,
                0,
                "",
                basis.tables(),
                basis.fields(),
                Map.of("METRIC:80", first, "METRIC:90", duplicate),
                basis.labels());
        var exact = new Basis(
                null, other, 0, "", basis.tables(), basis.fields(), Map.of("METRIC:80", first), basis.labels());
        var sql = new QuerySql();
        var omitted = new Plan("READY", null, "6", "SUM", "订单金额", null, List.of(), List.of());
        var differentOperation = new Plan("READY", null, "7", "COUNT_DISTINCT", "订单金额", null, List.of(), List.of());
        var supplied = new Plan("READY", null, "7", "SUM", "订单金额", null, List.of(order), List.of());

        assertThat(sql.completeMetricFields(omitted, List.of(ambiguous, exact))).isSameAs(omitted);
        assertThat(sql.completeMetricFields(omitted, List.of(exact))).isSameAs(omitted);
        assertThat(sql.completeMetricFields(differentOperation, List.of(exact))).isSameAs(differentOperation);
        assertThat(sql.completeMetricFields(supplied, List.of(exact))).isSameAs(supplied);

        // 分组列误填为求和列时，只能从当前发布的唯一已确认公式补回。
        var dimension = new Field("orders", "outlet_label");
        var proposal = new Plan(
                "READY",
                null,
                "7",
                "SUM",
                "订单金额",
                null,
                List.of(dimension),
                List.of(),
                null,
                new Grouping(dimension, "DESC", 5));
        assertThat(sql.completeMetricFields(proposal, List.of(exact)).fields()).containsExactly(order);
        assertThat(sql.completeMetricFields(proposal, List.of(exact)).grouping())
                .isEqualTo(proposal.grouping());
        assertThat(sql.completeMetricFields(proposal, List.of(ambiguous))).isSameAs(proposal);
        var wrongInput = new Plan(
                "READY",
                null,
                "7",
                "SUM",
                "订单金额",
                null,
                List.of(dimension, new Field("orders", "gross_amount")),
                List.of(),
                null,
                proposal.grouping());
        assertThat(sql.completeMetricFields(QuerySql.normalize(wrongInput), List.of(exact)))
                .isSameAs(wrongInput);
    }

    /**
     * 业务别名须来自字段治理，知识里的例子不能肯定还没核实的参数。
     */
    @Test
    void acceptsGovernedAliasButRejectsInventedFilter() {
        var code = new Field("equipment", "code");
        var column = new Column(6, 7, "code", "varchar", false, "", 1);
        var entry = new Entry(1, 1, false, null, List.of(column));
        var content = JsonMapper.builder()
                .build()
                .readTree(
                        """
                {"valueMappings":[{"code":"DEMO-1","meaning":"主冷却设备","queryAliases":"冷却机甲；主冷机"}]}
                """);
        var fact = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "6"), "7", 1, "1", "设备标识", content, List.of());
        var evidence = new Basis(
                null,
                null,
                0,
                "示例 DEMO-20。",
                Map.of("equipment", new Table(entry, Map.of("code", "设备标识"))),
                Map.of(),
                Map.of("COLUMN:6", fact),
                Map.of(code, "设备标识"));
        var compiler = new QuerySql();
        var memory = new Memory("2026-11-22T00:00:00Z", List.of(), List.of());
        var published =
                new Plan("READY", null, "1", "SUM", "库存", null, List.of(code), List.of(new Condition(code, "DEMO-1")));
        var guessed =
                new Plan("READY", null, "1", "SUM", "库存", null, List.of(code), List.of(new Condition(code, "DEMO-2")));
        assertThat(compiler.checkFilterEvidence(evidence, published, "查主冷机能耗", memory, List.of())
                        .published())
                .isTrue();
        compiler.checkFilterEvidence(evidence, guessed, "查 DEMO-2 的能耗", memory, List.of());
        assertThatThrownBy(() -> compiler.checkFilterEvidence(evidence, guessed, "查 DEMO-20 的能耗", memory, List.of()))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
    }

    /**
     * 规格数字不能命中同版文档中的示例分类编号。
     */
    @Test
    void ignoresNumericExampleFiltersOutsideTheRequestedDimension() {
        var category = new Field("equipment", "category_id");
        var column = new Column(6, 7, "category_id", "int", false, "", 1);
        var entry = new Entry(1, 1, false, null, List.of(column));
        var content = JsonMapper.builder()
                .build()
                .readTree("""
                {"valueMappings":[{"code":"1","meaning":"常规设备"}]}
                """);
        var fact = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "6"), "7", 1, "1", "分类编号", content, List.of());
        var basis = new Basis(
                null,
                null,
                0,
                "常规设备的分类编号为 1。",
                Map.of("equipment", new Table(entry, Map.of(category.column(), "分类编号"))),
                Map.of(),
                Map.of("COLUMN:6", fact),
                Map.of(category, "分类编号"));
        var filter = new Condition(category, "1");
        var proposal = new Plan("READY", null, "1", "VALUES", null, null, List.of(category), List.of(filter));
        var compiler = new QuerySql();
        var anchor = LocalDate.of(2026, 12, 6);

        assertThat(compiler.groundIndependentFilters(basis, proposal, "查看 1 升规格的设备", anchor)
                        .filters())
                .isEmpty();
        assertThat(compiler.groundIndependentFilters(basis, proposal, "查看分类编号为 1 的设备", anchor)
                        .filters())
                .containsExactly(filter);
    }

    /**
     * 纯日期追问使用上轮业务日跨月移动，同一口径保留其他条件，拒绝从多日走势猜基准。
     */
    @Test
    void followsOnlyOneConfirmedDateInTheSameMetric() {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var basis = basis("TABLE", stock, locked, date, null);
        var compiler = new QuerySql();
        var fixed = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "可售量",
                null,
                List.of(stock),
                List.of(new Condition(stock, "5"), new Condition(date, "2026-11-01")));
        var shifted = compiler.followBusinessDay(basis, fixed, fixed, -1);
        assertThat(shifted.time()).isEqualTo(new TimeSelection(date, "DAY", "2026-10-31", "2026-10-31", false));
        assertThat(shifted.filters()).containsExactly(new Condition(stock, "5"));
        assertThat(compiler.keepsBusinessDay("换成另一个规格，其他条件照旧。")).isTrue();
        assertThat(compiler.keepsBusinessDay("其他条件照旧，但改成昨天。")).isFalse();
        var series = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "可售量",
                null,
                List.of(stock),
                List.of(),
                new TimeSelection(date, "TREND", "2026-11-01", "2026-11-04", false));
        assertThat(compiler.followBusinessDay(basis, fixed, series, -1)).isNull();
    }

    /**
     * 上周追问沿用已验证的原计划，按业务自然周区间逐日执行。
     */
    @Test
    void keepsConfirmedFiltersWhenFollowingPreviousCalendarWeek() {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var evidence = basis("TABLE", stock, locked, date, null);
        var previous = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "库存",
                null,
                List.of(stock),
                List.of(new Condition(stock, "5"), new Condition(date, "2026-11-19")),
                new TimeSelection(date, "DAY", "2026-11-19", "2026-11-19", false));

        var week = new QuerySql().followPreviousWeek(evidence, previous, LocalDate.of(2026, 11, 24));

        assertThat(week.time()).isEqualTo(new TimeSelection(date, "TREND", "2026-11-16", "2026-11-22", false));
        assertThat(week.filters()).containsExactly(new Condition(stock, "5"));
        assertThat(week.metric()).isEqualTo(previous.metric());
    }

    /**
     * 已确认的指标名称与计算式要同时匹配，同片段的近义指标不能代替。
     */
    @Test
    void rejectsFormulaOfAnotherMetricWhenTheRequestedNameIsKnown() {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var json = JsonMapper.builder().build();
        var available = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "8"),
                "9",
                1,
                "10",
                "可售库存",
                json.readTree(
                        """
                        {"rule":"SUM(stock_snapshot.on_hand - stock_snapshot.locked)",
                         "metricRules":{"dateMode":"NONE","fixedFilters":[],"unitMode":"NONE"}}
                        """),
                List.of());
        var onHand = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "9"),
                "10",
                1,
                "10",
                "实际在库",
                json.readTree(
                        """
                        {"rule":"SUM(stock_snapshot.on_hand)","metricRules":{"dateMode":"NONE","fixedFilters":[],"unitMode":"NONE"}}
                        """),
                List.of());
        var section = basis("TABLE", stock, locked, date, available);
        var evidence = new Basis(
                section.source(),
                section.binding(),
                section.ordinal(),
                section.text(),
                section.tables(),
                section.fields(),
                Map.of("8", available, "9", onHand),
                section.labels());
        var compiler = new QuerySql();
        var mismatch = new Plan("READY", null, "1", "SUM", "可售库存", null, List.of(stock), List.of());
        var alias = new Plan("READY", null, "1", "SUM", "实际在库总量", null, List.of(stock), List.of());

        assertThatThrownBy(() -> compiler.compile(evidence, mismatch, true, "warehouse"))
                .isInstanceOf(QueryFailure.class);
        assertThat(compiler.compile(evidence, alias, true, "warehouse")
                        .columns()
                        .get(0)
                        .getLabel())
                .isEqualTo("实际在库");
    }

    /**
     * 日期解析与商品校验对「上周」使用同一组纯追问表达。
     */
    @ParameterizedTest
    @ValueSource(strings = {"上周？", "那么上个星期？", "那上周呢？"})
    void acceptsConfirmedProductForAllPreviousWeekFollowups(String question) {
        var code = new Field("product", "code");
        var evidence = new Basis(null, null, 0, "", Map.of(), Map.of(), Map.of(), Map.of(code, "SKU 编码"));
        var plan =
                new Plan("READY", null, "1", "SUM", "库存", null, List.of(code), List.of(new Condition(code, "DEMO-2")));
        var memory = new Memory(
                "2026-11-24T00:00:00Z", List.of(new MemoryTurn("confirmed", "查 DEMO-2 的库存", null, plan)), List.of());

        assertThat(QueryDates.previousWeekFollowup(question)).isTrue();
        assertThat(new QuerySql()
                        .checkFilterEvidence(evidence, plan, question, memory, List.of())
                        .contextRequestIds())
                .containsExactly("confirmed");
        assertThatThrownBy(() ->
                        new QuerySql().checkFilterEvidence(evidence, plan, question + "另查其他商品。", memory, List.of()))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 跨日去重的存在性指标不因为模型添加了示例日期而误缩小到当前业务日。
     */
    @Test
    void leavesCrossDayCountUnboundedWhenUserOmitsDate() {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var definition = JsonMapper.builder()
                .build()
                .readTree(
                        """
                {"rule":"COUNT(DISTINCT stock_snapshot.on_hand)",
                 "meaning":"统计有快照的唯一键。","usage":"跨日或跨仓出现的同一商品只计一次。",
                 "metricRules":{"dateMode":"NONE","fixedFilters":[],"unitMode":"NONE"}}
                """);
        var metric = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "8"),
                "9",
                1,
                "10",
                "有快照的商品数",
                definition,
                List.of(new GovernanceTargetVO("1", "COLUMN", "6")));
        var basis = basis("TABLE", stock, locked, date, metric);
        var plan = new Plan(
                "READY",
                null,
                "1",
                "COUNT_DISTINCT",
                "有快照的商品数",
                null,
                List.of(stock),
                List.of(new Condition(date, "2026-11-20")),
                new TimeSelection(date, "DAY", "2026-11-20", "2026-11-20", false));
        var resolved =
                new QuerySql().resolveTime(basis, plan, LocalDate.of(2026, 11, 22), "换个问题。常温饮料中，有库存快照的商品有多少种？", false);
        assertThat(resolved.filters()).isEmpty();
        assertThat(resolved.time()).isNull();
    }

    /**
     * PostgreSQL 以实际 Schema 限定行业表，既保留标识大小写，也不拼接用户业务值。
     */
    @Test
    void quotesPostgresSchemaAndBindsOpaqueRouteName() {
        var field = new Field("Parcel Log", "Route\"Key");
        var ref = new ObjectRef("logistics", "delivery_2026", "Parcel Log", "TABLE", null, null, null);
        var structure = new Structure(ref, List.of(), List.of(), List.of(), List.of());
        var column = new Column(7, 8, field.column(), "character varying", false, "", 0);
        var observation = new Observation(1, 1, 1L, 10L, null, null, null, structure, null);
        var table = new Table(new Entry(1, 1, false, observation, List.of(column)), Map.of());
        var content = JsonMapper.builder().build().createObjectNode().put("businessName", "配送线路");
        var fact =
                new GovernanceFactVO(new GovernanceTargetVO("1", "COLUMN", "7"), "9", 1, "7", "线路", content, List.of());
        var basis = new Basis(
                null,
                null,
                0,
                "",
                Map.of(field.table(), table),
                Map.of(),
                Map.of("COLUMN:7", fact),
                Map.of(field, "配送使用的线路标识"));
        var plan = new Plan(
                "READY",
                null,
                "7",
                "VALUES",
                null,
                null,
                List.of(field),
                List.of(new Condition(field, "North's route")));
        var compiled = new QuerySql().compile(basis, plan, false, "logistics");
        assertThat(compiled.sql())
                .isEqualTo(
                        "SELECT t0.\"Route\"\"Key\" FROM \"delivery_2026\".\"Parcel Log\" t0 WHERE t0.\"Route\"\"Key\" = ?");
        assertThat(compiled.parameters()).containsExactly("North's route");
        assertThat(compiled.columns()).containsExactly(new QueryColumnVO(field.column(), "配送线路"));
    }

    /**
     * 区域筛选可以通过已确认网点关联限定订单，网点字段只进入复合连接和血缘。
     */
    @Test
    void joinsOutletWithoutAddingItsFieldsToOrderAmountProjection() {
        var basis = orderBasis(
                relation(
                        "81",
                        """
                        {"pairs":[{"left":"11","right":"21"},{"left":"12","right":"22"}]}
                        """),
                relation(
                        "82",
                        """
                        {"pairs":[{"left":"31","right":"23"}]}
                        """),
                relation(
                        "83",
                        """
                        {"pairs":[{"left":"23","right":"41"}]}
                        """));
        var compiled = new QuerySql().compile(basis, orderRegionPlan(), true, "sales");

        assertThat(compiled.sql())
                .isEqualTo("SELECT SUM(t0.`amount`) FROM `sales`.`orders` t0"
                        + " JOIN `sales`.`outlet` t2 ON t0.`outlet_id` = t2.`id` AND t0.`tenant_id` = t2.`tenant_id`"
                        + " JOIN `sales`.`region` t1 ON t1.`id` = t2.`region_id` WHERE t1.`name` = ?");
        assertThat(compiled.parameters()).containsExactly("华东区");
        assertThat(compiled.columns()).containsExactly(new QueryColumnVO("value", "订单金额"));
        assertThat(compiled.projection()).containsExactly(new Field("orders", "amount"));

        // 中间表和两个关系修订进入执行血缘，不使用只有旁支关系的仓库。
        assertThat(compiled.usage().objects())
                .extracting(QueryUsage.ObjectRef::objectId)
                .containsExactly("1", "3", "2");
        assertThat(compiled.usage().objects().get(2).columns())
                .containsExactly(
                        new QueryUsage.ColumnRef("21", "21", List.of("JOIN")),
                        new QueryUsage.ColumnRef("22", "22", List.of("JOIN")),
                        new QueryUsage.ColumnRef("23", "23", List.of("JOIN")));
        assertThat(compiled.usage().facts())
                .filteredOn(fact -> "RELATION".equals(fact.kind()))
                .extracting(QueryUsage.FactRef::targetId)
                .containsExactly("81", "82");
    }

    /**
     * 已确认的直接关联足以满足查询时，继续使用原来的两表 SQL。
     */
    @Test
    void keepsTheDirectOrderRegionJoin() {
        var basis = orderBasis(
                relation(
                        "81",
                        """
                        {"pairs":[{"left":"11","right":"21"}]}
                        """),
                relation(
                        "82",
                        """
                        {"pairs":[{"left":"23","right":"31"}]}
                        """),
                relation(
                        "83",
                        """
                        {"pairs":[{"left":"14","right":"31"}]}
                        """));
        var compiled = new QuerySql().compile(basis, orderRegionPlan(), true, "sales");

        assertThat(compiled.sql())
                .isEqualTo("SELECT SUM(t0.`amount`) FROM `sales`.`orders` t0"
                        + " JOIN `sales`.`region` t1 ON t0.`region_id` = t1.`id` WHERE t1.`name` = ?");
        assertThat(compiled.usage().objects())
                .extracting(QueryUsage.ObjectRef::objectId)
                .containsExactly("1", "3");
    }

    /**
     * 缺失复合键时拒绝残缺路径，有两条已确认路径时也不能按长短挑选。
     */
    @Test
    void rejectsIncompleteOrAmbiguousOrderRegionPaths() {
        var orderOutlet =
                relation("81", """
                {"pairs":[{"left":"11","right":"21"}]}
                """);
        var outletRegion =
                relation("82", """
                {"pairs":[{"left":"23","right":"31"}]}
                """);
        var incomplete = orderBasis(
                orderOutlet,
                relation(
                        "82",
                        """
                {"pairs":[{"left":"23","right":"31"},{"left":"22","right":"99"}]}
                """));
        var ambiguous = orderBasis(
                orderOutlet,
                outletRegion,
                relation(
                        "83",
                        """
                        {"pairs":[{"left":"23","right":"41"}]}
                        """),
                relation(
                        "84",
                        """
                        {"pairs":[{"left":"42","right":"31"}]}
                        """));

        // 两种证据均不能生成可派发的 SQL。
        for (var basis : List.of(incomplete, ambiguous)) {
            assertThatThrownBy(() -> new QuerySql().compile(basis, orderRegionPlan(), true, "sales"))
                    .isInstanceOf(QueryFailure.class)
                    .hasMessage("KNOWLEDGE_INSUFFICIENT");
        }
    }

    /**
     * 只连接复合主键的一部分，或依赖隐式字符串转换时，不能证明每笔订单只累计一次。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"pairs\":[{\"left\":\"11\",\"right\":\"21\"}]}",
                "{\"pairs\":[{\"left\":\"15\",\"right\":\"21\"},{\"left\":\"12\",\"right\":\"22\"}]}"
            })
    void rejectsUnprovenAggregationGrainAcrossIntermediateTable(String keys) {
        var basis =
                orderBasis(relation("81", keys), relation("82", "{\"pairs\":[{\"left\":\"23\",\"right\":\"31\"}]}"));
        var explicitOutlet = orderRegionPlan(new Condition(new Field("outlet", "id"), "10"));

        for (var plan : List.of(orderRegionPlan(), explicitOutlet)) {
            // 显式筛选引用中间表时仍需证明这条实际联接不会扩大求和粒度。
            assertThatThrownBy(() -> new QuerySql().compile(basis, plan, true, "sales"))
                    .isInstanceOf(QueryFailure.class)
                    .hasMessage("KNOWLEDGE_INSUFFICIENT");
        }
    }

    /**
     * 视图旁路不能挡住普通表路径，也不能在普通表路径缺失时作为中间表使用。
     */
    @Test
    void ignoresViewAlternativesWhenResolvingIntermediateTables() {
        var orderOutlet =
                relation("81", "{\"pairs\":[{\"left\":\"11\",\"right\":\"21\"},{\"left\":\"12\",\"right\":\"22\"}]}");
        var outletRegion = relation("82", "{\"pairs\":[{\"left\":\"23\",\"right\":\"31\"}]}");
        var orderView = relation("83", "{\"pairs\":[{\"left\":\"11\",\"right\":\"41\"}]}");
        var viewRegion = relation("84", "{\"pairs\":[{\"left\":\"42\",\"right\":\"31\"}]}");
        var compiler = new QuerySql();
        var plan = orderRegionPlan();

        assertThat(compiler.compile(
                                orderBasis("VIEW", orderOutlet, outletRegion, orderView, viewRegion),
                                plan,
                                true,
                                "sales")
                        .sql())
                .isEqualTo(compiler.compile(orderBasis(orderOutlet, outletRegion), plan, true, "sales")
                        .sql());
        assertThatThrownBy(() -> compiler.compile(orderBasis("VIEW", orderView, viewRegion), plan, true, "sales"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
    }

    /**
     * 同表不同区域键不能由重排决定。反向书写同一等式的候选仍等价。
     */
    @Test
    void selectsEquivalentJoinKeysButRejectsConflictingKeysInEitherOrder() {
        var orderOutlet =
                relation("81", "{\"pairs\":[{\"left\":\"11\",\"right\":\"21\"},{\"left\":\"12\",\"right\":\"22\"}]}");
        var compiler = new QuerySql();
        var plan = orderRegionPlan();
        var current = compiler.compile(
                orderBasis(orderOutlet, relation("82", "{\"pairs\":[{\"left\":\"23\",\"right\":\"31\"}]}")),
                plan,
                true,
                "sales");
        var equivalent = compiler.compile(
                orderBasis(orderOutlet, relation("83", "{\"pairs\":[{\"left\":\"31\",\"right\":\"23\"}]}")),
                plan,
                true,
                "sales");
        var historical = compiler.compile(
                orderBasis(orderOutlet, relation("84", "{\"pairs\":[{\"left\":\"24\",\"right\":\"31\"}]}")),
                plan,
                true,
                "sales");

        assertThat(QueryTableSelection.select(List.of(equivalent, current), Set.of()))
                .hasValue(0);
        for (var candidates : List.of(List.of(current, historical), List.of(historical, current))) {
            // 无论哪个不同口径先召回都应拦住派发。
            assertThatThrownBy(() -> QueryTableSelection.select(candidates, Set.of()))
                    .isInstanceOf(QueryFailure.class)
                    .hasMessage("KNOWLEDGE_INSUFFICIENT");
        }
    }

    /**
     * 日期追问只使用原关联修订，混有其他区域键的片段也按原键编译。
     */
    @Test
    void retainsOnlyOriginalRelationRevisionsForDateFollowup() {
        var orderOutlet =
                relation("81", "{\"pairs\":[{\"left\":\"11\",\"right\":\"21\"},{\"left\":\"12\",\"right\":\"22\"}]}");
        var currentRegion = relation("82", "{\"pairs\":[{\"left\":\"23\",\"right\":\"31\"}]}");
        var historicalRegion = relation("83", "{\"pairs\":[{\"left\":\"24\",\"right\":\"31\"}]}");
        var revisedRegion = relation("82", "{\"pairs\":[{\"left\":\"24\",\"right\":\"31\"}]}");
        revisedRegion.setRevisionId("92");

        var date = new Field("orders", "business_day");
        var original = orderRegionPlan(new Condition(date, "2026-11-25"));
        var compiler = new QuerySql();
        var previous = compiler.compile(orderBasis(orderOutlet, currentRegion), original, true, "sales");
        var usage = previous.usage();

        assertThat(usage.historicalBasis(orderBasis(orderOutlet, historicalRegion), original))
                .isNull();
        assertThat(usage.historicalBasis(orderBasis(orderOutlet, revisedRegion), original))
                .isNull();
        var mixed = orderBasis(orderOutlet, currentRegion, historicalRegion);
        var fixed = usage.historicalBasis(mixed, original);
        assertThat(fixed.facts().values()).contains(currentRegion).doesNotContain(historicalRegion);

        var moved = compiler.followBusinessDay(fixed, original, original, -1);
        var plan = compiler.historicalConditions(fixed, moved, original, "那前一天呢？", moved.time());
        var actual = compiler.compile(fixed, plan, true, "sales");
        var other = compiler.compile(orderBasis(orderOutlet, historicalRegion), plan, true, "sales");
        assertThat(usage.sameHistoricalScope(actual.usage())).isTrue();
        assertThat(usage.sameHistoricalScope(other.usage())).isFalse();
        assertThat(actual.joinKeys()).isEqualTo(previous.joinKeys());
        assertThat(actual.parameters()).containsExactly(LocalDate.of(2026, 11, 24), "华东区");
    }

    /**
     * 即使本轮提议使用另一个同名指标，也只在原计算公式上改变明确指定的日期。
     */
    @Test
    void retainsTheOriginalFormulaWhenOnlyTheDateChanges() {
        var orderOutlet =
                relation("81", "{\"pairs\":[{\"left\":\"11\",\"right\":\"21\"},{\"left\":\"12\",\"right\":\"22\"}]}");
        var outletRegion = relation("82", "{\"pairs\":[{\"left\":\"23\",\"right\":\"31\"}]}");
        var current = orderBasis(orderOutlet, outletRegion);
        var gross = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "86"),
                "86",
                1,
                "10",
                "订单金额",
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
                        {"rule":"SUM(orders.gross_amount)","metricRules":{"dateMode":"NONE","fixedFilters":[],"unitMode":"NONE"}}
                        """),
                List.of());
        var facts = new LinkedHashMap<>(current.facts());
        facts.put("86", gross);
        var basis = new Basis(
                current.source(),
                current.binding(),
                current.ordinal(),
                current.text(),
                current.tables(),
                current.fields(),
                facts,
                current.labels());
        var date = new Field("orders", "business_day");
        var original = orderRegionPlan(new Condition(date, "2026-11-25"));
        var proposal = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                List.of(new Field("orders", "gross_amount")),
                orderRegionPlan().filters());
        var compiler = new QuerySql();
        var question = "改查 2026-11-24，其他条件不变";
        var changed =
                compiler.changedHistoricalDate(basis, original, proposal, question, null, LocalDate.of(2026, 11, 24));
        var plan = compiler.historicalConditions(basis, proposal, original, question, changed);
        var compiled = compiler.compile(basis, plan, true, "sales");

        assertThat(compiled.sql()).startsWith("SELECT SUM(t0.`amount`)").doesNotContain("gross_amount");
        assertThat(compiled.parameters()).containsExactly(LocalDate.of(2026, 11, 24), "华东区");
        assertThat(compiler.withHistoricalMetric(proposal, original).fields()).isEqualTo(original.fields());
    }

    /**
     * 日期、固定状态和币种必须来自同一份已确认结构，文字说明不能代替。
     */
    @Test
    void enforcesStructuredMetricRulesWithPublishedDependencies() {
        var basis = orderBasis(relation("83", "{\"pairs\":[{\"left\":\"14\",\"right\":\"31\"}]}"));
        var fact = basis.facts().get("80");
        var definition = (ObjectNode) fact.getContent();
        definition.remove("metricRules");
        definition.put("usage", "按业务日期汇总，只统计已支付订单，不同币种不得混加。");
        var compiler = new QuerySql();
        var plan = orderRegionPlan();
        var today = LocalDate.of(2026, 11, 25);
        assertThatThrownBy(() -> compiler.resolveTime(basis, plan, today, "查华东区订单金额", false))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");

        var mapper = JsonMapper.builder().build();
        definition.set(
                "metricRules",
                mapper.valueToTree(new MetricRulesDTO("BUSINESS_DAY", "16", List.of(), "NONE", null, null)));
        assertThatThrownBy(() -> compiler.resolveTime(basis, plan, today, "查华东区订单金额", false))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
        // 日期列在目录中存在还不够，也必须属于该指标正式依赖。
        fact.setDependencies(List.of(new GovernanceTargetVO("1", "COLUMN", "16")));
        var dated = compiler.resolveTime(basis, plan, today, "查华东区订单金额", false);
        assertThat(compiler.compile(basis, dated, true, "sales").parameters()).contains(today);
        assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");

        fact.setDependencies(
                List.of(new GovernanceTargetVO("1", "COLUMN", "18"), new GovernanceTargetVO("1", "COLUMN", "19")));
        definition.set(
                "metricRules",
                mapper.valueToTree(new MetricRulesDTO(
                        "NONE", null, List.of(new MetricFilterDTO("18", "PAID")), "COLUMN", null, "19")));
        var compiled = compiler.compile(basis, plan, true, "sales");
        // 实际支付条件和同币种校验进入 SQL，无需模型重复输出这些条件。
        assertThat(compiled.sql())
                .contains(
                        "t0.`payment_state` = ?",
                        "MIN(CASE WHEN t0.`amount` IS NOT NULL THEN t0.`currency_code` END)",
                        "MIN(CAST(CASE WHEN t0.`amount` IS NOT NULL THEN t0.`currency_code` END AS BINARY))",
                        "COUNT(CASE WHEN t0.`amount` IS NOT NULL THEN 1 END)");
        assertThat(compiled.parameters()).containsExactly("PAID", "华东区");
        assertThat(compiled.verifiesUnit()).isTrue();
        var conflict = orderRegionPlan(new Condition(new Field("orders", "payment_state"), "UNPAID"));
        assertThatThrownBy(() -> compiler.compile(basis, conflict, true, "sales"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");

        // 模型使用逻辑表列，无须按人类说明猜测日期、支付状态和币种。
        fact.setDependencies(List.of(
                new GovernanceTargetVO("1", "COLUMN", "16"),
                new GovernanceTargetVO("1", "COLUMN", "18"),
                new GovernanceTargetVO("1", "COLUMN", "19")));
        definition.set(
                "metricRules",
                mapper.valueToTree(new MetricRulesDTO(
                        "BUSINESS_DAY", "16", List.of(new MetricFilterDTO("18", "PAID")), "COLUMN", null, "19")));
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        var published = new Basis(
                basis.source(),
                binding,
                basis.ordinal(),
                basis.text(),
                basis.tables(),
                basis.fields(),
                basis.facts(),
                basis.labels());
        var evidence = published.snippet().getMetrics().stream()
                .filter(metric -> metric.getMetricRules() != null)
                .findFirst()
                .orElseThrow();
        var rules = evidence.getMetricRules();
        assertThat(rules.dateField()).isEqualTo(new Field("orders", "business_day"));
        assertThat(rules.fixedFilters()).containsExactly(new Condition(new Field("orders", "payment_state"), "PAID"));
        assertThat(rules.unitMode()).isEqualTo("COLUMN");
        assertThat(rules.unitField()).isEqualTo(new Field("orders", "currency_code"));
    }

    /**
     * 仅允许覆盖实际业务日期的关系，缺少日期或复合限制无法证明时不派发。
     */
    @Test
    void validatesPublishedRelationDatesBeforeSelectingAJoinPath() {
        var orderOutlet =
                relation("81", "{\"pairs\":[{\"left\":\"11\",\"right\":\"21\"},{\"left\":\"12\",\"right\":\"22\"}]}");
        var outletRegion = relation("82", "{\"pairs\":[{\"left\":\"23\",\"right\":\"31\"}]}");
        var definition = (ObjectNode) outletRegion.getContent();
        definition.put("usage", "自 2026-11-25 开始生效（含当日）");
        definition.putObject("relationWindow").put("mode", "DATE_RANGE").put("validFrom", "2026-11-25");
        var basis = orderBasis(orderOutlet, outletRegion);
        var compiler = new QuerySql();
        var date = new Field("orders", "business_day");
        var outside = orderRegionPlan(new Condition(date, "2026-11-24"));
        var inside = orderRegionPlan(new Condition(date, "2026-11-25"));
        var trend = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                inside.fields(),
                orderRegionPlan().filters(),
                new TimeSelection(date, "TREND", "2026-11-24", "2026-11-26", false));

        for (var plan : List.of(outside, trend, orderRegionPlan())) {
            // 区间跨过有效起点或没有唯一业务日期时，不能选用这段关联。
            assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales"))
                    .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.gap())
                            .isNull())
                    .hasMessage("KNOWLEDGE_INSUFFICIENT");
        }
        assertThatThrownBy(() -> compiler.compile(basis, outside, true, "sales"))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> {
                    // 已有两段键但一段时间不符，应能据实际业务日期独立核对。
                    var review = failure.joinAssessment();
                    assertThat(review.reason()).isEqualTo("RELATION_NOT_APPLICABLE");
                    assertThat(review.dateField()).isEqualTo(date);
                    assertThat(review.dateBounds()).containsExactly("2026-11-24");
                    assertThat(review.relations()).hasSize(2).anySatisfy(relation -> {
                        // 该段未选用的键和正式适用期来自同一关联修订。
                        assertThat(relation.applicable()).isFalse();
                        assertThat(relation.usage())
                                .isEqualTo(definition.path("usage").asText());
                        assertThat(relation.validFrom()).isEqualTo("2026-11-25");
                        assertThat(relation.keys()).hasSize(1);
                    });
                });
        assertThatThrownBy(() -> compiler.compile(orderBasis(orderOutlet), outside, true, "sales"))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> {
                    // 缺失另一段只提供现有键，不能误报适用期不符。
                    assertThat(failure.joinAssessment().reason()).isEqualTo("RELATION_PATH_UNVERIFIABLE");
                    assertThat(failure.joinAssessment().relations()).hasSize(1);
                });
        assertThat(compiler.compile(basis, inside, true, "sales").sql()).contains("JOIN `sales`.`outlet`");
        definition.remove("relationWindow");
        definition.put("usage", "此关系仅适用于 2026-11-25 起的已付款订单。");
        assertThatThrownBy(() -> compiler.compile(basis, inside, true, "sales"))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> {
                    // 缺失适用规则指向具体关联，不依赖本次日期文字。
                    assertThat(failure.diagnostic()).isEqualTo("RELATION_APPLICABILITY_UNVERIFIABLE");
                    assertThat(failure.gap())
                            .isEqualTo(new QueryFailure.Gap("RELATION_APPLICABILITY", "82", List.of()));
                });

        definition.put("usage", "2026 年 11 月 25 日以后才能用于区域归属。");
        for (var plan : List.of(outside, inside)) {
            // 无结构化窗口时，正文日期不能用于选择关联。
            assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales"))
                    .isInstanceOf(QueryFailure.class)
                    .hasMessage("KNOWLEDGE_INSUFFICIENT");
        }
        var nextDay = orderRegionPlan(new Condition(date, "2026-11-26"));
        assertThatThrownBy(() -> compiler.compile(basis, nextDay, true, "sales"))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.diagnostic())
                        .isEqualTo("RELATION_APPLICABILITY_UNVERIFIABLE"));
        definition.put("usage", "此关系仅适用于 2026 年 11 月 25 日起的订单，较早记录不得使用该关系归属区域另限已支付。");
        assertThatThrownBy(() -> compiler.compile(basis, nextDay, true, "sales"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
        definition.put("usage", "２０２６年１１月２５日以后才能用于区域归属。");
        assertThatThrownBy(() -> compiler.compile(basis, outside, true, "sales"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
        definition.put("usage", "二〇二六年十一月二十五日以后的归属记录。");
        assertThatThrownBy(() -> compiler.compile(basis, nextDay, true, "sales"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
    }

    /**
     * 明确或缺失日期窗口都不能覆盖仍未结构化的支付状态限制。
     */
    @ParameterizedTest
    @ValueSource(strings = {"NONE", "DATE_RANGE"})
    void refusesJoinsWithUnsupportedStatusConditions(String mode) {
        var relation = relation("83", "{\"pairs\":[{\"left\":\"14\",\"right\":\"31\"}]}");
        var content = (ObjectNode) relation.getContent();
        var window = content.putObject("relationWindow").put("mode", mode);
        if ("DATE_RANGE".equals(mode)) {
            // 计划日期在窗口内，应只因为支付条件无法执行而拒绝。
            window.put("validFrom", "2026-11-25");
        }
        var plan = orderRegionPlan(new Condition(new Field("orders", "business_day"), "2026-11-26"));
        for (var name : List.of("meaning", "rule", "usage")) {
            // 三处都可能保存治理文字中的额外条件。
            content.put(name, "仅适用于已支付订单");
            assertThatThrownBy(() -> new QuerySql().compile(orderBasis(relation), plan, true, "sales"))
                    .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.diagnostic())
                            .isEqualTo("RELATION_APPLICABILITY_UNVERIFIABLE"));
            content.remove(name);
        }
        content.put("rule", "orders.payment_state = 'PAID'");
        assertThatThrownBy(() -> new QuerySql().compile(orderBasis(relation), plan, true, "sales"))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.diagnostic())
                        .isEqualTo("RELATION_APPLICABILITY_UNVERIFIABLE"));
        content.remove("rule");

        assertThat(new QuerySql()
                        .compile(orderBasis(relation), plan, true, "sales")
                        .sql())
                .contains(" JOIN ");
    }

    /**
     * 限定状态时展示本次筛选事实，不复述全量定义或披露具体参数。
     */
    @Test
    void explainsOnlyTheEffectiveFilteredScope() {
        var plan = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                List.of(new Field("orders", "amount")),
                List.of(new Condition(new Field("orders", "payment_state"), "PAID")));
        var compiled = new QuerySql().compile(orderBasis(), plan, true, "sales");
        assertThat(compiled.parameters()).containsExactly("PAID");
        assertThat(compiled.scope()).contains("已按指定条件筛选").doesNotContain("PAID", "订单金额合计");
    }

    /**
     * 模拟规划器已识别订单金额和用户所述区域，下游自行解析所需关联。
     */
    private Plan orderRegionPlan(Condition... extra) {
        var filters = new ArrayList<>(List.of(new Condition(new Field("region", "name"), "华东区")));
        filters.addAll(List.of(extra));
        return new Plan("READY", null, "1", "SUM", "订单金额", null, List.of(new Field("orders", "amount")), filters);
    }

    /**
     * 用同一合成目录验证不同发布关联，所有字段采用确切目录编号。
     */
    private Basis orderBasis(GovernanceFactVO... relations) {
        return orderBasis("TABLE", relations);
    }

    /**
     * 保留复合主键和普通表类型，按需要把旁路对象替换为视图。
     */
    private Basis orderBasis(String warehouseType, GovernanceFactVO... relations) {
        var tables = Map.of(
                "orders",
                        orderTable(
                                1,
                                "orders",
                                "TABLE",
                                List.of(),
                                orderColumn(11, "outlet_id", "int"),
                                orderColumn(12, "tenant_id", "int"),
                                orderColumn(13, "amount", "decimal(12,2)"),
                                orderColumn(14, "region_id", "int"),
                                orderColumn(15, "outlet_label", "varchar(30)"),
                                orderColumn(16, "business_day", "date"),
                                orderColumn(17, "gross_amount", "decimal(12,2)"),
                                orderColumn(18, "payment_state", "varchar(12)"),
                                orderColumn(19, "currency_code", "varchar(3)"),
                                orderColumn(101, "price", "decimal(12,2)"),
                                orderColumn(102, "quantity", "int"),
                                orderColumn(103, "order_id", "bigint")),
                "outlet",
                        orderTable(
                                2,
                                "outlet",
                                "TABLE",
                                List.of("id", "tenant_id"),
                                orderColumn(21, "id", "int"),
                                orderColumn(22, "tenant_id", "int"),
                                orderColumn(23, "region_id", "int"),
                                orderColumn(24, "previous_region_id", "int")),
                "region",
                        orderTable(
                                3,
                                "region",
                                "TABLE",
                                List.of("id"),
                                orderColumn(31, "id", "int"),
                                orderColumn(32, "name", "varchar(40)"),
                                orderColumn(33, "budget", "decimal"),
                                orderColumn(34, "rate", "decimal")),
                "warehouse",
                        orderTable(
                                4,
                                "warehouse",
                                warehouseType,
                                List.of(),
                                orderColumn(41, "id", "int"),
                                orderColumn(42, "region_id", "int")));
        var fields = tables.entrySet().stream()
                .flatMap(table -> table.getValue().entry().columns().stream()
                        .map(column ->
                                Map.entry(Long.toString(column.columnId()), new Field(table.getKey(), column.name()))))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        var labels = fields.values().stream().collect(Collectors.toMap(field -> field, Field::column));
        var metric = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "80"),
                "80",
                1,
                "10",
                "订单金额",
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
                        {"rule":"SUM(orders.amount)","meaning":"订单金额合计",
                         "metricRules":{"dateMode":"NONE","fixedFilters":[],"unitMode":"NONE"}}
                        """),
                List.of());
        var facts = Stream.concat(Stream.of(metric), Arrays.stream(relations))
                .collect(Collectors.toMap(fact -> fact.getTarget().getTargetId(), fact -> fact));
        return new Basis(null, null, 0, "订单区域统计", tables, fields, facts, labels);
    }

    /**
     * 使用与正式查询一致的关联事实格式和复合键结构。
     */
    private GovernanceFactVO relation(String id, String content) {
        return new GovernanceFactVO(
                new GovernanceTargetVO("1", "RELATION", id),
                id,
                1,
                "10",
                "已确认关联",
                JsonMapper.builder().build().readTree(content),
                List.of());
    }

    /**
     * 为每张测试表保留独立目录对象编号，用于核对实际血缘。
     */
    private Table orderTable(long id, String name, String type, List<String> primaryKey, Column... columns) {
        var ref = new ObjectRef("sales", "", name, type, "", null, null);
        var primary = primaryKey.stream()
                .map(field -> new Key("PRIMARY", field, 1, null, null, true))
                .toList();
        var structure = new Structure(ref, List.of(), primary, List.of(), List.of());
        var observation = new Observation(id, 1, 1L, 10L, null, null, null, structure, null);
        return new Table(new Entry(id, 1, false, observation, List.of(columns)), Map.of());
    }

    /**
     * 简化测试列的构造，字段与修订均用该列唯一编号。
     */
    private Column orderColumn(long id, String name, String type) {
        return new Column(id, id, name, type, false, "", (int) id);
    }

    /**
     * 保留同一确切字段和指标，仅测试真实目录对象类型变化。
     */
    private Basis basis(String type, Field stock, Field locked, Field date, GovernanceFactVO metric) {
        var ref = new ObjectRef("warehouse", "", "stock_snapshot", type, "", null, null);
        var structure = new Structure(ref, List.of(), List.of(), List.of(), List.of());
        var observation = new Observation(1, 1, 1L, 10L, null, null, null, structure, null);
        var catalog = new Entry(
                1,
                1,
                false,
                observation,
                List.of(
                        new Column(6, 7, "business_date", "date", false, "", 3),
                        new Column(8, 9, "on_hand", "decimal(9,2)", false, "", 4),
                        new Column(10, 11, locked.column(), "decimal(9,2)", false, "", 5)));
        var available = Map.of("stock_snapshot", new Table(catalog, Map.of()));
        var labels = Map.of(stock, "实际在库", locked, "锁定量", date, "业务日");
        return new Basis(
                null,
                null,
                0,
                "合成证据示例为 12 箱。",
                available,
                Map.of("6", date),
                metric == null ? Map.of() : Map.of("8", metric),
                labels);
    }
}
