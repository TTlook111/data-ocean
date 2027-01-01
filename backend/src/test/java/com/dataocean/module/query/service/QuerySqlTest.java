package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.entity.dto.MetricFilterDTO;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.DefinitionReview.JoinEndpoint;
import com.dataocean.module.governance.service.SemanticCatalog.Expression;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryCorpus.Table;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Grouping;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 校验首条库存场景中暴露的双列运算偏差及实际目录边界。
 */
class QuerySqlTest {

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
        assertThatThrownBy(() -> new QuerySql().compile(orderBasis(), count, true, "sales"))
                .isInstanceOf(QueryFailure.class);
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
        var equivalent = new Plan("READY", null, "1", "SUM", "设备能耗强度", "千瓦时/台", List.of(amount), List.of());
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
        var merged = QueryCorpus.scopedBases(List.of(metric), List.of(dimension), plan)
                .get(0);
        assertThat(metric.labels()).doesNotContainKey(group);
        var compiled = sql.compile(merged, plan, true, "sales");
        assertThat(compiled.sql()).contains("GROUP BY", "outlet_label", "SUM(");
        assertThat(compiled.usage().withBasis(merged, List.of(), List.of()).knowledge())
                .extracting(QueryUsage.KnowledgeRef::fragment)
                .containsExactly(0, 1);
        assertThat(compiled.usage().withBasis(merged, List.of(), List.of()).schemaVersion())
                .isEqualTo(2);
        // 跨发布、同名替换和二次组合均不成为候选。
        var foreign = new Basis(
                null, mock(Binding.class), 1, "其他版本", data.tables(), data.fields(), data.facts(), data.labels());
        var replaced =
                new Basis(null, binding, 2, "不同目录", orderBasis().tables(), data.fields(), data.facts(), data.labels());
        assertThat(QueryCorpus.scopedBases(List.of(metric), List.of(foreign, replaced, merged), plan))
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
        var incomplete = QueryCorpus.scopedBases(List.of(metric), List.of(dimension), disconnected)
                .get(0);
        assertThatThrownBy(() -> sql.compile(incomplete, disconnected, true, "sales"))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 统计键和分组已确认，独立筛选位于同版另一片段时保留真实 COUNT DISTINCT 和全部条件。
     */
    @Test
    void bindsMissingFilterFromOneAuthorizedScopeWithoutChangingCount() {
        var data = orderBasis(relation("81", "{\"pairs\":[{\"left\":\"14\",\"right\":\"31\"}]}"));
        var count = calculation(data, "COUNT(DISTINCT orders.order_id)", "COUNT_DISTINCT", "笔", "103");
        var id = data.fields().get("103");
        var group = data.fields().get("15");
        var filter = data.fields().get("32");
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        when(binding.documentRevisionId()).thenReturn(2L);
        var metric = new Basis(
                null,
                binding,
                0,
                "去重订单",
                Map.of("orders", data.tables().get("orders")),
                Map.of("103", id, "15", group),
                Map.of("80", data.facts().get("80")),
                Map.of(id, "订单编号", group, "网点"));
        var auxiliary = new Basis(null, binding, 1, "区域筛选", data.tables(), data.fields(), data.facts(), data.labels());
        var plan = new Plan(
                "READY",
                null,
                "1",
                count.operation(),
                count.metric(),
                count.unit(),
                count.fields(),
                List.of(new Condition(filter, "一区")),
                null,
                new Grouping(group, "DESC", 3));
        var compiler = new QuerySql();
        assertThat(QueryCorpus.scopeFields(plan)).containsExactly(group, filter);
        assertThatThrownBy(() -> compiler.compile(metric, plan, true, "sales")).isInstanceOf(QueryFailure.class);
        var merged = QueryCorpus.scopedBases(List.of(metric), List.of(auxiliary), plan)
                .get(0);
        var compiled = compiler.compile(merged, plan, true, "sales");
        assertThat(compiled.sql())
                .contains(
                        "COUNT(DISTINCT",
                        "GROUP BY",
                        "outlet_label",
                        " JOIN `sales`.`region`",
                        "`name` = ?",
                        "LIMIT ?");
        assertThat(compiled.parameters()).contains("一区", 3);
        assertThat(compiled.usage().withBasis(merged, List.of(), List.of()).knowledge())
                .extracting(QueryUsage.KnowledgeRef::fragment)
                .containsExactly(0, 1);
        // 缺失完整筛选列的候选、异版本及已组合的片段均不可替代授权依据。
        var absent = new Basis(null, binding, 2, "缺筛选列", data.tables(), Map.of(), Map.of(), Map.of());
        var foreign = new Basis(
                null, mock(Binding.class), 1, "其他发布", data.tables(), data.fields(), data.facts(), data.labels());
        assertThat(QueryCorpus.scopedBases(List.of(metric), List.of(absent, foreign, merged), plan))
                .isEmpty();
        assertThat(QueryCorpus.scopedBases(List.of(merged), List.of(auxiliary), plan))
                .isEmpty();
    }

    /**
     * 新版节点得到已授权发布的名称索引，旧协议保持原证据形状以恢复历史回执。
     */
    @Test
    void publishedMetricIdentityIndexOnlyAppearsInNewWorkflow() {
        var data = orderBasis();
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        var basis = new Basis(null, binding, 0, "确认指标", data.tables(), data.fields(), data.facts(), data.labels())
                .withRetrieval(List.of("订单金额", "另外一个已发布指标"), "仅供重排的确认别名");
        assertThat(basis.rankingText()).isEqualTo("仅供重排的确认别名");
        assertThat(basis.text()).isEqualTo("确认指标");
        assertThat(Basis.evidenceSnippet(basis, 3).getPublishedMetricNames()).isNull();
        var evidence = Basis.evidenceSnippet(basis, 4);
        assertThat(evidence.getPublishedMetricNames()).containsExactly("订单金额", "另外一个已发布指标");
        assertThat(evidence.getMetrics()).extracting(metric -> metric.getName()).containsExactly("订单金额");
        assertThat(QueryProtocol.dispatched(4)).isTrue();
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
     * 稳定列引用与外层参数分别编译。甚至类似 SQL 的业务编码也只能作为参数。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void compilesApprovedTreesWithoutExecutingTheirText(boolean mysql) {
        var basis = orderBasis();
        var rule =
                """
            {"operator":"COUNT_DISTINCT","arguments":[{"operator":"WHEN_NOT_EQUAL","arguments":[
            {"operator":"COLUMN","value":"orders.payment_state"},
            {"operator":"LITERAL","value":"X' OR 1=1"},
            {"operator":"COLUMN","value":"orders.order_id"}]}]}
            """;
        var plan = calculation(basis, rule, "EXPRESSION", "条", "18", "103");
        var result = new QuerySql().compile(basis, plan, mysql, "sales");
        assertThat(result.sql())
                .contains("COUNT(DISTINCT CASE WHEN", " <> ? THEN ")
                .doesNotContain("1=1");
        assertThat(result.parameters()).containsExactly("X' OR 1=1");
        for (var invalid : List.of(
                rule.replace("WHEN_NOT_EQUAL", "EXECUTE"),
                rule.replace("orders.order_id", "unseen.external"),
                rule.replace("orders.order_id", "orders.order_id; DELETE"),
                rule.replace("LITERAL", "NUMBER"))) {
            // 越权列、伪造操作和非法常量都不能形成可执行计划。
            var forged = calculation(basis, invalid, "EXPRESSION", "条", "18", "103");
            assertThatThrownBy(() -> new QuerySql().compile(basis, forged, mysql, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 无可核实主键或跨表的去重指令不得改变来源行粒度。
     */
    @Test
    void refusesUnverifiedDistinctKeys() {
        var basis = orderBasis();
        var rule =
                """
            {"operator":"DISTINCT_BY","arguments":[{"operator":"COLUMN","value":"orders.amount"},
            {"operator":"COLUMN","value":"orders.region_id"}]}
            """;
        var plan = calculation(basis, rule, "EXPRESSION", "元", "13", "14");
        assertThatThrownBy(() -> new QuerySql().compile(basis, plan, true, "sales"))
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
        assertThat(standard.operation()).isEqualTo("SUM");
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
     * 两种方言都在关联后按行相乘、按汇总量相除，不允许颠倒输入或复用未确认的物理列。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bindsOrderedCompositeInputs(boolean mysql) {
        var basis = orderBasis();
        var compiler = new QuerySql();
        var product = calculation(basis, "SUM(orders.price * orders.quantity)", "SUM_PRODUCT", "元", "101", "102");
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
     * 按条件去重时，分子条件、公共筛选、排序中的分子和截取数按 SQL 顺序参数化。
     */
    @Test
    void isolatesSubsetAndConvertsDisplayScale() {
        var basis = orderBasis();
        var compiler = new QuerySql();
        var rule = "COUNT(DISTINCT CASE WHEN orders.payment_state='VOID' THEN orders.order_id END)"
                + "/COUNT(DISTINCT orders.order_id)";
        var share = calculation(basis, rule, "COUNT_SHARE", "%", "103", "18");
        var percent = compiler.compile(basis, share, false, "sales");
        assertThat(percent.sql())
                .contains("COUNT(DISTINCT CASE WHEN", " = ? THEN ", " * 100.0", "NULLIF(COUNT(DISTINCT")
                .doesNotContain("VOID", " WHERE ");
        assertThat(percent.parameters()).containsExactly("VOID");
        assertThat(percent.usage().objects().get(0).columns())
                .contains(new QueryUsage.ColumnRef("18", "18", List.of("COMPUTE", "FILTER", "SHARE_SUBSET")));
        var group = new Grouping(basis.fields().get("15"), "DESC", 3);
        var ranked = new Plan(
                "READY",
                null,
                "1",
                share.operation(),
                share.metric(),
                "成",
                share.fields(),
                List.of(new Condition(basis.fields().get("19"), "USD")),
                null,
                group,
                null,
                10);
        var compiled = compiler.compile(basis, ranked, true, "sales");
        assertThat(compiled.unit()).isEqualTo("成");
        assertThat(compiled.sql())
                .contains(" * 10.0", "WHERE t0.`currency_code` = ?", "LIMIT ?")
                .doesNotContain("VOID");
        assertThat(compiled.parameters()).containsExactly("VOID", "USD", "VOID", 3);

        // 切换到不同的分子条件时，两份发布不能视为等价。
        var other = orderBasis();
        var alternative = calculation(other, rule.replace("VOID", "OPEN"), "COUNT_SHARE", "%", "103", "18");
        var left = new QueryCandidate(share, basis, percent, null, null);
        var right = new QueryCandidate(
                alternative, other, compiler.compile(other, alternative, false, "sales"), null, null);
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

        // 回执必须与 JDBC 重排后的参数对应，同时保持原始条件索引。
        var shape = compiled.actual();
        assertThat(shape.predicates())
                .extracting(QueryProtocol.PredicateUse::operator)
                .containsExactly("IN", "IN", "NE", "EQ");
        assertThat(shape.predicates())
                .extracting(QueryProtocol.PredicateUse::source)
                .containsExactly(1, 0, 2, 3);
        assertThat(shape.predicates())
                .extracting(QueryProtocol.PredicateUse::position)
                .containsExactly(1, 2, 3, 4);
        assertThat(shape.dimension()).isEqualTo(group);
        assertThat(shape.direction()).isEqualTo("ASC");
        assertThat(shape.maximum()).isEqualTo(3);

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
    void compilesOnlyVerifiedDifference() {
        var stock = new Field("stock_snapshot", "on_hand");
        var locked = new Field("stock_snapshot", "locked");
        var date = new Field("stock_snapshot", "business_date");
        var proposal = new Plan(
                "READY",
                null,
                "1",
                "SUM_DIFFERENCE",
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
        var plan = proposal;
        var result = new QuerySql().compile(basis("TABLE", stock, locked, date, metric), plan, true, "warehouse");
        assertThat(result.sql())
                .isEqualTo(
                        "SELECT SUM(t0.`on_hand` - t0.`locked`) FROM `warehouse`.`stock_snapshot` t0 WHERE t0.`business_date` = ?");
        assertThat(result.parameters()).containsExactly(LocalDate.of(2026, 11, 20));
        assertThat(result.scope()).contains("2026-11-20", "实际在库扣除锁定。", "不计在途");
        assertThat(result.unit()).isEqualTo("箱");
        // 同一段文字同时出现在定义与边界时只显示一次，不影响任何执行参数。
        ((ObjectNode) metricBody).put("usage", metricBody.path("meaning").asString());
        var repeated = new QuerySql().compile(basis("TABLE", stock, locked, date, metric), plan, true, "warehouse");
        assertThat(repeated.scope()).containsOnlyOnce("实际在库扣除锁定。");
        assertThat(repeated.sql()).isEqualTo(result.sql());
        assertThat(repeated.parameters()).isEqualTo(result.parameters());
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
        // Java 不再自行解释指标名后缀。
        assertThatThrownBy(() -> compiler.compile(evidence, alias, true, "warehouse"))
                .isInstanceOf(QueryFailure.class);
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
     * 可用维度属于发布依赖，但不应让缺少维度记录的事实行从总计中消失。
     */
    @ParameterizedTest
    @CsvSource({"COUNT_DISTINCT,103,COUNT(DISTINCT orders.order_id),笔", "SUM,102,SUM(orders.quantity),件"})
    void requiresOnlyTablesUsedByTheBoundCalculation(String operation, String id, String formula, String unit) {
        var basis = orderBasis(relation("81", "{\"pairs\":[{\"left\":\"14\",\"right\":\"31\"}]}"));
        var plan = calculation(basis, formula, operation, unit, id);
        var metric = basis.facts().get("80");
        metric.setDependencies(
                List.of(new GovernanceTargetVO("1", "COLUMN", id), new GovernanceTargetVO("3", "COLUMN", "32")));
        var compiler = new QuerySql();
        var total = compiler.compile(basis, plan, true, "sales");
        assertThat(total.sql()).doesNotContain(" JOIN ").endsWith("FROM `sales`.`orders` t0");
        assertThat(total.usage().objects())
                .extracting(QueryUsage.ObjectRef::objectId)
                .containsExactly("1");
        assertThat(total.joinKeys()).isEmpty();

        // 真实分组与筛选仍要引入完整的连接键，原守卫继续核验可用维度和权限范围。
        var region = basis.fields().get("32");
        var ruled = (ObjectNode) metric.getContent().path("metricRules");
        ruled.putArray("dimensionFieldIds").add("32");
        var grouped = new Plan(
                "READY",
                null,
                "1",
                operation,
                plan.metric(),
                unit,
                plan.fields(),
                List.of(),
                null,
                new Grouping(region, null, null));
        var filtered = compiler.withTime(plan, List.of(new Condition(region, "甲区")), null);
        for (var request : List.of(grouped, filtered)) {
            // 引用维度的计划不能复用仅访问事实表的血缘。
            var result = compiler.compile(basis, request, true, "sales");
            assertThat(result.sql()).contains(" JOIN `sales`.`region`", "t0.`region_id` = t1.`id`");
            assertThat(result.usage().objects())
                    .extracting(QueryUsage.ObjectRef::objectId)
                    .containsExactly("1", "3");
        }
        assertThat(compiler.compile(basis, plan, true, "sales").sql()).isEqualTo(total.sql());
        // 缺失引用仍是发布完整性错误，未参与本次计算也不能越过。
        metric.setDependencies(List.of(new GovernanceTargetVO("3", "COLUMN", "9999")));
        assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales")).isInstanceOf(QueryFailure.class);
    }

    /**
     * 未直接展示的单位校验列和指标固定限制仍然需要参与关联。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retainsNonProjectedExecutionConstraints(boolean checksUnit) {
        var basis = orderBasis(relation("81", "{\"pairs\":[{\"left\":\"14\",\"right\":\"31\"}]}"));
        var metric = basis.facts().get("80");
        metric.setDependencies(
                List.of(new GovernanceTargetVO("1", "COLUMN", "13"), new GovernanceTargetVO("3", "COLUMN", "32")));
        var rules = (ObjectNode) metric.getContent().path("metricRules");
        if (checksUnit) {
            // 单位列必须来自实际连接，不能只保留计量值。
            rules.put("unitMode", "COLUMN").put("unitFieldId", "32");
        } else {
            // 固定条件同样会参与 WHERE，即使模型没有复述。
            rules.putArray("fixedFilters").addObject().put("fieldId", "32").put("value", "甲区");
        }
        var plan = new Plan(
                "READY", null, "1", "SUM", "订单金额", null, List.of(basis.fields().get("13")), List.of());
        var result = new QuerySql().compile(basis, plan, true, "sales");
        assertThat(result.sql()).contains(" JOIN `sales`.`region`", "t1.`name`");
        assertThat(result.verifiesUnit()).isEqualTo(checksUnit);
        assertThat(result.parameters()).isEqualTo(checksUnit ? List.of() : List.of("甲区"));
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

        // 反向声明的关联也应生成同一份复核证据，同时保留复合键的全部成分。
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        var data = orderBasis(orderOutlet, relation("82", "{\"pairs\":[{\"left\":\"23\",\"right\":\"31\"}]}"));
        var basis = new Basis(null, binding, 0, "同版关系", data.tables(), data.fields(), data.facts(), data.labels());
        var evidence = QueryCandidate.candidateEvidence(basis, plan, current);
        assertThat(evidence.joinKeys())
                .containsExactly(
                        List.of(data.fields().get("11"), data.fields().get("21")),
                        List.of(data.fields().get("12"), data.fields().get("22")),
                        List.of(data.fields().get("23"), data.fields().get("31")));
        assertThat(QueryCandidate.candidateEvidence(basis, plan, equivalent).joinKeys())
                .isEqualTo(evidence.joinKeys());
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

        var plan = orderRegionPlan(new Condition(date, "2026-11-24"));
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
        var compiler = new QuerySql();
        var plan = orderRegionPlan(new Condition(date, "2026-11-24"));
        var compiled = compiler.compile(basis, plan, true, "sales");

        assertThat(compiled.sql()).startsWith("SELECT SUM(t0.`amount`)").doesNotContain("gross_amount");
        assertThat(compiled.parameters()).containsExactly(LocalDate.of(2026, 11, 24), "华东区");
        assertThat(plan.fields()).isEqualTo(original.fields());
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
        assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");

        var mapper = JsonMapper.builder().build();
        definition.set(
                "metricRules",
                mapper.valueToTree(new MetricRulesDTO("BUSINESS_DAY", "16", List.of(), "NONE", null, null)));
        assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales"))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
        // 日期列在目录中存在还不够，也必须属于该指标正式依赖。
        fact.setDependencies(List.of(new GovernanceTargetVO("1", "COLUMN", "16")));
        var dated = compiler.withTime(
                plan,
                plan.filters(),
                new TimeSelection(basis.fields().get("16"), "DAY", today.toString(), today.toString(), false));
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
        // 单列区域关联可以核对两端字段身份。网点复合主键中的单列不能独立证明唯一。
        var names = JsonMapper.builder().build();
        basis.facts()
                .put(
                        "COLUMN:23",
                        new GovernanceFactVO(
                                new GovernanceTargetVO("2", "COLUMN", "23"),
                                "23",
                                1,
                                "10",
                                "所属区域",
                                names.readTree("{\"businessName\":\"所属区域\"}"),
                                List.of()));
        basis.facts()
                .put(
                        "COLUMN:31",
                        new GovernanceFactVO(
                                new GovernanceTargetVO("3", "COLUMN", "31"),
                                "31",
                                1,
                                "10",
                                "区域编号",
                                names.readTree("{\"businessName\":\"区域编号\"}"),
                                List.of()));
        var reviewer = mock(DefinitionReview.class);
        when(reviewer.inspect(any(DefinitionReview.Input.class))).thenAnswer(call -> {
            // 交给 Python 的主键标记来自该次编译的同版物理结构。
            var input = call.<DefinitionReview.Input>getArgument(0);
            assertThat(input.joinKeys())
                    .containsExactly(
                            new DefinitionReview.JoinKey("所属区域", false, true),
                            new DefinitionReview.JoinKey("区域编号", true, false));
            return new DefinitionReview.Decision(true, List.of());
        });
        var compiler = new QuerySql(reviewer);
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
                                .isEqualTo(definition.path("usage").asString());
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
        when(reviewer.inspect(any(DefinitionReview.Input.class)))
                .thenReturn(new DefinitionReview.Decision(false, List.of()));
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
     * 两张表实际建立的外键才能证明历史关联，不能借同名表、另一列或半个复合键。
     */
    @Test
    void requiresCompleteForeignKeyToExactPeer() {
        var source = new ObjectRef("lab", "raw", "reading", "TABLE", "", null, null);
        var station = new ObjectRef("lab", "public", "station", "TABLE", "", null, null);
        var target = new Structure(station, List.of(), List.of(), List.of(), List.of());
        var key = new Key("fk_station", "site", 1, "public.station", "id", false);
        var second = new Key("fk_station", "area", 2, "public.station", "area", false);
        var single = new Structure(source, List.of(), List.of(), List.of(key), List.of());
        assertThat(new JoinEndpoint(single, "site", "").referencesPeer(new JoinEndpoint(target, "id", "")))
                .isTrue();
        assertThat(new JoinEndpoint(single, "site", "").referencesPeer(new JoinEndpoint(target, "area", "")))
                .isFalse();
        assertThat(new JoinEndpoint(single, "area", "").referencesPeer(new JoinEndpoint(target, "id", "")))
                .isFalse();
        for (var keys : List.of(
                List.of(key, second),
                List.of(new Key(null, "site", 2, "public.station", "id", false)),
                List.of(new Key(null, "site", 1, "other.station", "id", false)))) {
            // 键组必须完整，且目标引用使用源端提供的限定路径。
            var invalid = new Structure(source, List.of(), List.of(), keys, List.of());
            assertThat(new JoinEndpoint(invalid, "site", "").referencesPeer(new JoinEndpoint(target, "id", "")))
                    .isFalse();
        }
    }

    /**
     * 为每张测试表保留独立目录对象编号，用于核对实际血缘。
     */
    private Table orderTable(long id, String name, String type, List<String> primaryKey, Column... columns) {
        var ref = new ObjectRef("sales", "", name, type, "", null, null);
        var primary = primaryKey.stream()
                .map(field -> new Key("PRIMARY", field, 1, null, null, true))
                .toList();
        // 网点与区域的外键在目录中按一个独立的完整约束登记。
        List<Key> foreign = "outlet".equals(name)
                ? List.of(new Key("fk_region", "region_id", 1, "region", "id", false))
                : List.of();
        var structure = new Structure(ref, List.of(), primary, foreign, List.of());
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

    /**
     * 逐日顺序只作用于时间列，保留绑定的状态与日期范围。
     */
    @ParameterizedTest
    @ValueSource(strings = {"TREND", "TREND_DESC"})
    void ordersBusinessDaysWithoutRankingCounts(String mode) {
        var basis = orderBasis();
        var metric = basis.facts().get("80");
        metric.setLabel("订单数");
        metric.setDependencies(List.of(new GovernanceTargetVO("1", "COLUMN", "16")));
        var content = (ObjectNode) metric.getContent();
        content.put("rule", "COUNT(DISTINCT orders.order_id)");
        ((ObjectNode) content.path("metricRules"))
                .put("dateMode", "BUSINESS_DAY")
                .put("dateFieldId", "16");
        var time = new TimeSelection(basis.fields().get("16"), mode, "2026-10-12", "2026-10-18", false);
        var plan = new Plan(
                "READY",
                null,
                "1",
                "COUNT_DISTINCT",
                "订单数",
                null,
                List.of(basis.fields().get("103")),
                List.of(new Condition(basis.fields().get("18"), "PENDING")),
                time);
        var result = new QuerySql().compile(basis, plan, true, "sales");
        // 每天每个网点独立去重，不能按单一日期轴传给折线图。
        var grouped = new Plan(
                "READY",
                null,
                "1",
                "COUNT_DISTINCT",
                "订单数",
                null,
                plan.fields(),
                plan.filters(),
                time,
                new Grouping(basis.fields().get("15"), null, null));
        var bySite = new QuerySql().compile(basis, grouped, true, "sales");
        assertThat(bySite.sql()).contains("GROUP BY t0.`business_day`, t0.`outlet_label`");
        assertThat(bySite.series()).isNull();
        assertThat(bySite.columns())
                .extracting(column -> column.getName())
                .containsExactly("date", "dimension", "value");
        assertThat(result.sql())
                .contains("COUNT(DISTINCT", "GROUP BY", "ORDER BY")
                .endsWith("`business_day`" + ("TREND_DESC".equals(mode) ? " DESC" : ""))
                .doesNotContain("LIMIT", "PENDING");
        assertThat(result.parameters()).contains("PENDING");
    }

    /**
     * 窗口闭区间和类型必须有效，比较窗口不能吞掉同列的独立限制。
     */
    @ParameterizedTest
    @CsvSource({
        "DAY,2024-01-01,2024-01-02",
        "RANGE,2024-01-02,2024-01-01",
        "TREND,2024-01-01,2025-01-01",
        "DAY,,2024-01-01",
        "DAY,2024-01-01,",
        ",2024-01-01,2024-01-01",
        "FREE,2024-01-01,2024-01-01",
        "MONTH_COMPARE,2024-01-01,2024-02-29"
    })
    void refusesAmbiguousTimeBindings(String mode, String start, String end) {
        var basis = orderBasis();
        var date = basis.fields().get("16");
        var extra = "MONTH_COMPARE".equals(mode) ? List.of(new Condition(date, "2024-02-02")) : List.<Condition>of();
        var plan = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                List.of(basis.fields().get("13")),
                extra,
                new TimeSelection(date, mode, start, end, false));
        assertThatThrownBy(() -> new QuerySql().compile(basis, plan, true, "sales"))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 拒绝不完整的投影与范围，不允许自动变成无条件明细。
     */
    @Test
    void refusesBrokenSelectAndScope() {
        var basis = orderBasis();
        var amount = basis.fields().get("13");
        var fields = List.of(amount);
        var date = basis.fields().get("16");
        var compiler = new QuerySql();
        for (var plan : List.of(
                new Plan("READY", null, "1", null, null, null, fields, List.of()),
                new Plan("READY", null, "1", "VALUES", null, null, null, List.of()),
                new Plan("READY", null, "1", "VALUES", null, null, fields, null),
                new Plan("READY", null, "1", "VALUES", null, null, List.of(), List.of()),
                new Plan("READY", null, "1", "VALUES", null, null, Collections.nCopies(5, amount), List.of()),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "VALUES",
                        null,
                        null,
                        fields,
                        Collections.nCopies(9, new Condition(amount, "1"))),
                new Plan("READY", null, "1", "EXECUTE", null, null, fields, List.of()),
                new Plan("READY", null, "1", "SUM", null, null, List.of(new Field("external", "amount")), List.of()),
                new Plan("READY", null, "1", "SUM", null, null, Collections.singletonList(null), List.of()),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "VALUES",
                        null,
                        null,
                        fields,
                        List.of(),
                        null,
                        new Grouping(amount, null, null)),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "VALUES",
                        null,
                        null,
                        fields,
                        List.of(),
                        new TimeSelection(date, "MONTH_COMPARE", "2024-01-01", "2024-02-29", false)),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "VALUES",
                        null,
                        null,
                        fields,
                        List.of(),
                        new TimeSelection(amount, "DAY", "2024-01-01", "2024-01-01", false)),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "VALUES",
                        null,
                        null,
                        fields,
                        List.of(),
                        new TimeSelection(null, "DAY", "2024-01-01", "2024-01-01", false)))) {
            // 统一边界必须拒绝，不能以空指针代替。
            assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
        for (var condition : Arrays.asList(
                null,
                new Condition(null, "1"),
                new Condition(amount, null),
                new Condition(amount, " "),
                new Condition(amount, "1".repeat(121)),
                new Condition(amount, "9".repeat(66)))) {
            var plan = new Plan("READY", null, "1", "VALUES", null, null, fields, Collections.singletonList(condition));
            assertThatThrownBy(() -> compiler.compile(basis, plan, true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 倍率只允许协议规定的类型、倍率及非空单位。
     */
    @ParameterizedTest
    @CsvSource({"VALUES,10,元", "COUNT_SHARE,0,%", "COUNT_SHARE,10,", "COUNT_SHARE,100,' '"})
    void rejectsInvalidScale(String operation, int factor, String unit) {
        var basis = orderBasis();
        var share = calculation(
                basis,
                "COUNT(DISTINCT CASE WHEN orders.payment_state='VOID' THEN orders.order_id END)"
                        + "/COUNT(DISTINCT orders.order_id)",
                "COUNT_SHARE",
                "%",
                "103",
                "18");
        var plan = new Plan(
                "READY",
                null,
                "1",
                operation,
                share.metric(),
                unit,
                share.fields(),
                List.of(),
                null,
                null,
                null,
                factor);
        assertThatThrownBy(() -> new QuerySql().compile(basis, plan, true, "sales"))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.parameterMismatch())
                        .isTrue());
    }

    /**
     * 必填条件必须唯一、正向且真实绑定。分组只能使用同版目录明列的列。
     */
    @Test
    void enforcesRequiredAndPermittedFields() {
        var basis = orderBasis();
        var fact = basis.facts().get("80");
        var site = basis.fields().get("15");
        var state = basis.fields().get("18");
        fact.setDependencies(Stream.of("13", "15", "18")
                .map(id -> new GovernanceTargetVO("1", "COLUMN", id))
                .toList());
        var rules = (ObjectNode) fact.getContent().path("metricRules");
        rules.putArray("requiredFilterFieldIds").add("18");
        rules.putArray("dimensionFieldIds").add("15");
        var compiler = new QuerySql();
        var required = new Condition(state, "X");
        var fields = List.of(basis.fields().get("13"));
        var accepted = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                fields,
                List.of(required),
                null,
                new Grouping(site, null, null));
        assertThat(compiler.compile(basis, accepted, true, "sales").parameters())
                .containsExactly("X");
        for (var filters : List.of(
                List.<Condition>of(),
                List.of(new Condition(state, "X", true)),
                List.of(required, required),
                List.of(new Condition(site, "X")),
                Collections.<Condition>singletonList(null))) {
            var rejected = compiler.withTime(accepted, filters, null);
            assertThatThrownBy(() -> compiler.compile(basis, rejected, true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
        for (var field : Arrays.asList(null, state)) {
            var rejected = new Plan(
                    "READY",
                    null,
                    "1",
                    "SUM",
                    "订单金额",
                    null,
                    fields,
                    List.of(required),
                    null,
                    new Grouping(field, null, null));
            assertThatThrownBy(() -> compiler.compile(basis, rejected, true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 按列核验单位时，排名不能依靠所取的前几行推断总体单位。
     */
    @Test
    void requiresBoundUnitBeforeRanking() {
        var basis = orderBasis();
        var fact = basis.facts().get("80");
        fact.setDependencies(List.of(new GovernanceTargetVO("1", "COLUMN", "19")));
        var rules = (ObjectNode) fact.getContent().path("metricRules");
        rules.put("unitMode", "COLUMN").put("unitFieldId", "19");
        var currency = basis.fields().get("19");
        var plan = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "订单金额",
                null,
                List.of(basis.fields().get("13")),
                List.of(new Condition(currency, "EUR")),
                null,
                new Grouping(basis.fields().get("15"), "DESC", 2));
        var compiler = new QuerySql();
        var result = compiler.compile(basis, plan, false, "sales");
        assertThat(result.sql()).contains("COLLATE \"C\"", "ORDER BY");
        assertThat(result.parameters()).containsExactly("EUR", 2);
        for (var filters : List.of(
                List.<Condition>of(),
                List.of(new Condition(currency, "EUR", true)),
                List.of(new Condition(basis.fields().get("18"), "X")))) {
            assertThatThrownBy(() -> compiler.compile(basis, compiler.withTime(plan, filters, null), true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 数值树只产生固定运算与参数占位符，行内运算与聚合后的运算保持顺序。
     */
    @Test
    void preservesNestedArithmeticAndConditionalParameterOrder() {
        var basis = orderBasis();
        var params = new ArrayList<>();
        var fields = List.of(basis.fields().get("13"), basis.fields().get("18"));
        var renderer =
                new QueryExpression(basis, fields, List.of("amount", "state"), params, new QueryUsage.Capture(basis));
        var value = new Expression("COLUMN", "0", null);
        var state = new Expression("COLUMN", "1", null);
        var scale = new Expression("NUMBER", "2", null);
        var test = op("WHEN_EQUAL", state, new Expression("LITERAL", "X", null), value);
        var fallback = op("COALESCE", test, scale);
        var rows = op("DIVIDE", op("SUBTRACT", fallback, scale), op("MULTIPLY", value, scale));
        var sum = op("SUM", rows);
        var result = renderer.compile(
                op("ROUND", op("DIVIDE", op("MULTIPLY", sum, scale), op("SUBTRACT", op("COUNT", state), scale))));
        assertThat(result)
                .startsWith("ROUND(")
                .contains("SUM(", "COUNT(state)", "COALESCE(CASE WHEN state = ? THEN amount END, ?)", "NULLIF(")
                .doesNotContain("X");
        var two = BigDecimal.valueOf(2);
        assertThat(params).containsExactly("X", two, two, two, two, two);
        for (var invalid : List.of(
                value,
                op("SUM", state),
                op("SUM", op("COUNT", value)),
                op("SUM", new Expression("COLUMN", "-1", null)),
                op("SUM", new Expression("COLUMN", "2", null)),
                op("COUNT", op("WHEN_EQUAL", scale, state, value)),
                op("COUNT", op("WHEN_EQUAL", state, scale, value)))) {
            assertThatThrownBy(() -> renderer.compile(invalid)).isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 构建完成绑定的运算节点。
     */
    private Expression op(String operator, Expression... operands) {
        return new Expression(operator, null, List.of(operands));
    }

    /**
     * 单列主键允许按键去重，维度只在去重后分组。排序与时间展开会改变范围。
     */
    @Test
    void distinctAggregationPreservesRealKeyAndGroup() {
        var data = orderBasis();
        var tables = new LinkedHashMap<>(data.tables());
        tables.put(
                "orders",
                orderTable(
                        1,
                        "orders",
                        "TABLE",
                        List.of("order_id"),
                        orderColumn(13, "amount", "decimal"),
                        orderColumn(103, "order_id", "bigint"),
                        orderColumn(15, "outlet_label", "varchar"),
                        orderColumn(16, "business_day", "date")));
        var basis = new Basis(null, null, 0, "", tables, data.fields(), data.facts(), data.labels());
        var rule =
                """
 {"operator":"DISTINCT_BY","arguments":[{"operator":"COLUMN","value":"orders.amount"},
 {"operator":"COLUMN","value":"orders.order_id"}]}
 """;
        var plan = calculation(basis, rule, "EXPRESSION", "元", "13", "103");
        var compiler = new QuerySql();
        var date = basis.fields().get("16");
        assertThat(compiler.compile(basis, plan, true, "sales").sql())
                .startsWith("SELECT SUM(source_value) FROM (SELECT DISTINCT");
        var grouped = new Plan(
                "READY",
                null,
                "1",
                "EXPRESSION",
                plan.metric(),
                plan.unit(),
                plan.fields(),
                List.of(),
                null,
                new Grouping(basis.fields().get("15"), null, null));
        assertThat(compiler.compile(basis, grouped, false, "sales").sql())
                .contains("SELECT group_value, SUM(source_value)", "GROUP BY group_value");
        for (var time : List.of(
                new TimeSelection(date, "TREND", "2024-01-01", "2024-02-29", false),
                new TimeSelection(date, "MONTH_COMPARE", "2024-01-01", "2024-02-29", false))) {
            assertThatThrownBy(() -> compiler.compile(basis, compiler.withTime(plan, List.of(), time), true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 相同物理列只有在时间、投影、方向、范围都相同时才可作为同一候选交付。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {"same", "later", "extra", "column", "direction", "value", "group", "operation", "projection"})
    void comparesActualBoundScopeInBothDirections(String change) {
        var basis = orderBasis();
        var state = basis.fields().get("18");
        var day = basis.fields().get("16");
        var amount = basis.fields().get("13");
        var date = new TimeSelection(day, "DAY", "2026-01-01", "2026-01-01", true);
        var condition = new Condition(state, "A");
        var first = new Plan("READY", null, "1", "SUM", "订单金额", null, List.of(amount), List.of(condition), date);
        var secondTime = "later".equals(change) ? "2026-01-02" : "2026-01-01";
        var filters =
                switch (change) {
                    case "extra" -> List.of(
                            condition, new Condition(basis.fields().get("15"), "outlet"));
                    case "column" -> List.of(new Condition(basis.fields().get("15"), "A"));
                    case "direction" -> List.of(new Condition(state, "A", true));
                    case "value" -> List.of(new Condition(state, "B"));
                    default -> List.of(condition, new Condition(day, secondTime));
                };
        boolean detail = "operation".equals(change);
        var other = new Plan(
                "READY",
                null,
                "1",
                detail ? "VALUES" : "SUM",
                detail ? null : "订单金额",
                null,
                List.of(amount),
                filters,
                new TimeSelection(day, "DAY", secondTime, secondTime, false),
                "group".equals(change) ? new Grouping(state, null, null) : null);
        var compiler = new QuerySql();
        var left = new QueryCandidate(first, basis, compiler.compile(basis, first, true, "sales"), null, null);
        var compiled = compiler.compile(basis, other, true, "sales");
        if ("projection".equals(change)) {
            // 同名指标也可能因为单位核实而读取额外的授权列。
            compiled = new QuerySql.Compiled(
                    compiled.sql(),
                    compiled.parameters(),
                    compiled.columns(),
                    List.of(amount, state),
                    compiled.unit(),
                    compiled.scope(),
                    compiled.verifiesUnit(),
                    compiled.series(),
                    compiled.usage(),
                    compiled.joinKeys());
        }
        var right = new QueryCandidate(other, basis, compiled, null, null);
        QuerySql.ValueComparison comparison = (source, field, a, b) -> a.equals(b);
        assertThat(left.sameOutcome(right, comparison)).isEqualTo("same".equals(change));
        assertThat(right.sameOutcome(left, comparison)).isEqualTo("same".equals(change));
    }

    /**
     * 聚合内的参数和比较运算必须参与冲突核对，不能只比较返回列和外层筛选。
     */
    @ParameterizedTest
    @ValueSource(strings = {"same", "literal", "operator"})
    void comparesExpressionParametersAndTemplates(String change) {
        var rule =
                """
 {"operator":"COUNT_DISTINCT","arguments":[{"operator":"WHEN_EQUAL","arguments":[
 {"operator":"COLUMN","value":"orders.payment_state"},{"operator":"LITERAL","value":"PENDING"},
 {"operator":"COLUMN","value":"orders.order_id"}]}]}
 """;
        var a = orderBasis();
        var b = orderBasis();
        var one = calculation(a, rule, "EXPRESSION", "笔", "18", "103");
        var modified =
                switch (change) {
                    case "literal" -> rule.replace("PENDING", "APPROVED");
                    case "operator" -> rule.replace("WHEN_EQUAL", "WHEN_NOT_EQUAL");
                    default -> rule;
                };
        var two = calculation(b, modified, "EXPRESSION", "笔", "18", "103");
        var compiler = new QuerySql();
        var left = new QueryCandidate(one, a, compiler.compile(a, one, true, "sales"), null, null);
        var right = new QueryCandidate(two, b, compiler.compile(b, two, true, "sales"), null, null);
        assertThat(left.sameOutcome(right, (basis, field, x, y) -> x.equals(y))).isEqualTo("same".equals(change));
    }

    /**
     * 候选拼接只能补同版可定位的维度，缺失原度量依赖或维度未获授权时不能借用其他片段。
     */
    @Test
    void rejectsUnprovenCrossSectionComposition() {
        var data = orderBasis();
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(1L);
        var amount = data.fields().get("13");
        var site = data.fields().get("15");
        var group = new Grouping(site, null, null);
        var plan = new Plan("READY", null, "1", "SUM", "订单金额", null, List.of(amount), List.of(), null, group);
        var metric = new Basis(
                null, binding, 0, "指标", data.tables(), Map.of("13", amount), data.facts(), Map.of(amount, "金额"));
        var column = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "15"),
                "15",
                1,
                "1",
                "网点",
                JsonMapper.builder().build().readTree("{}"),
                List.of());
        var dimension = new Basis(
                null,
                binding,
                1,
                "维度",
                data.tables(),
                data.fields(),
                Map.of("COLUMN:15", column, "other", data.facts().get("80")),
                data.labels());
        var composed = QueryCorpus.scopedBases(List.of(metric), List.of(dimension), plan)
                .get(0);
        assertThat(composed.facts()).containsKey("COLUMN:15").doesNotContainKey("other");
        assertThat(Basis.evidenceSnippet(composed, 3).getSection()).isNull();
        var foreign =
                new Basis(mock(Source.class), binding, 1, "外源", data.tables(), data.fields(), Map.of(), data.labels());
        var missing = new Basis(null, binding, 2, "无字段", data.tables(), Map.of(), Map.of(), Map.of());
        assertThat(QueryCorpus.scopedBases(List.of(metric), List.of(metric, composed, foreign, missing), plan))
                .isEmpty();
        var withoutFields = new Basis(null, binding, 2, "无度量", data.tables(), Map.of(), Map.of(), Map.of());
        assertThat(QueryCorpus.scopedBases(List.of(data, composed, withoutFields, dimension), List.of(dimension), plan))
                .isEmpty();
        var fact = data.facts().get("80");
        fact.setDependencies(List.of(new GovernanceTargetVO("1", "COLUMN", "18")));
        assertThat(QueryCorpus.scopedBases(List.of(metric), List.of(dimension), plan))
                .isEmpty();
        fact.setDependencies(null);
        assertThat(QueryCorpus.scopedBases(List.of(metric), List.of(dimension), plan))
                .isEmpty();
        for (var incomplete : List.of(
                new Plan("READY", null, "1", "SUM", "订单金额", null, List.of(amount), List.of()),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "SUM",
                        "订单金额",
                        null,
                        List.of(amount),
                        List.of(),
                        null,
                        new Grouping(null, null, null)),
                new Plan("READY", null, "1", "SUM", "订单金额", null, List.of(), List.of(), null, group))) {
            assertThat(QueryCorpus.scopedBases(List.of(metric), List.of(dimension), incomplete))
                    .isEmpty();
        }
    }

    /**
     * 临时求和必须指向同一修订的已授权列，不得借用同名指标。
     */
    @Test
    void independentFieldSumRequiresPublishedPermission() {
        var authorized = JsonMapper.builder().build().createObjectNode().put("businessName", "金额");
        var basis = orderBasis(new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "13"), "13", 1, "10", "金额", authorized, List.of()));
        // 正式发布按类型加编号索引，通用测试构造器只使用裸编号。
        basis.facts().put("COLUMN:13", basis.facts().remove("13"));
        var value = basis.fields().get("13");
        var day = basis.fields().get("16");
        var period = new TimeSelection(day, "DAY", "2026-01-01", "2026-01-01", false);
        var plan = new Plan("READY", null, "1", "FIELD_SUM", "金额", "元", List.of(value), List.of(), period);
        var sql = new QuerySql();
        assertThatThrownBy(() -> sql.compile(basis, plan, true, "sales")).isInstanceOf(QueryFailure.class);

        // 明确给出可加性和单位后，临时汇总才能独立编译。
        var content = (ObjectNode) basis.fact("COLUMN", 13L).getContent();
        content.put("usageRule", "SUM").put("unit", "元").put("fieldRole", "MEASURE");
        var output = sql.compile(basis, plan, true, "sales");
        assertThat(output.sql()).contains("SUM(");
        assertThat(output.scope()).contains("临时计算");
        assertThat(output.unit()).isEqualTo("元");
    }

    /**
     * 两个汇总独立绑定日期，不产生明细乘积，零分母由模板保护。
     */
    @Test
    void combinesOnlyVerifiedTotals() {
        var other = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "81"),
                "81",
                1,
                "10",
                "原价",
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
                {"rule":"SUM(orders.gross_amount)","meaning":"原价合计",
                "metricRules":{"dateMode":"BUSINESS_DAY","dateFieldId":"16",
                "fixedFilters":[],"unitMode":"FIXED","unit":"元"}}
                """),
                List.of(new GovernanceTargetVO("1", "COLUMN", "17"), new GovernanceTargetVO("1", "COLUMN", "16")));
        var basis = orderBasis(other);
        var metric = basis.facts().get("80");
        ((ObjectNode) metric.getContent().path("metricRules"))
                .put("dateMode", "BUSINESS_DAY")
                .put("dateFieldId", "16")
                .put("unitMode", "FIXED")
                .put("unit", "元");
        metric.setDependencies(
                List.of(new GovernanceTargetVO("1", "COLUMN", "13"), new GovernanceTargetVO("1", "COLUMN", "16")));
        var day = new TimeSelection(basis.fields().get("16"), "DAY", "2026-01-01", "2026-01-01", false);
        var a = new QueryProtocol.Operand("订单金额", "SUM", basis.fields().get("13"), day, "元", List.of());
        var b = new QueryProtocol.Operand("原价", "SUM", basis.fields().get("17"), day, "元", List.of());
        var plan = new Plan(
                "READY",
                null,
                "1",
                "TOTAL_RATIO",
                null,
                "倍",
                List.of(a.field(), b.field()),
                List.of(),
                null,
                null,
                null,
                null,
                List.of(a, b));
        var result = new QuerySql().compile(basis, plan, true, "sales");
        assertThat(result.sql()).contains("NULLIF").doesNotContain(" JOIN ");
        assertThat(result.parameters()).hasSize(2);
        assertThat(result.usage().facts())
                .extracting(QueryUsage.FactRef::targetId)
                .contains("80", "81");
    }

    /**
     * 名录核对只有两个参数位置且不返回业务原值。
     */
    @Test
    void checksOnlyBoundMemberCandidates() {
        var body = JsonMapper.builder().build().createObjectNode().put("businessName", "门店名称");
        var basis = orderBasis(new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "15"), "15", 1, "10", "门店名称", body, List.of()));
        basis.facts().put("COLUMN:15", basis.facts().remove("15"));
        var sql = new QuerySql();
        assertThat(sql.memberStatement(basis, basis.fields().get("15"), true, "sales"))
                .contains("EXISTS")
                .contains("outlet_label")
                .contains(" = ?");
        assertThatThrownBy(() -> sql.memberStatement(basis, basis.fields().get("13"), true, "sales"))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 严格核实组合计划外形和每个子计划的权限依据，不能在外层偷偷附加筛选。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "operation",
                "size",
                "fields",
                "group",
                "time",
                "factor",
                "filters",
                "unit",
                "invalidUnit",
                "date",
                "secondDate",
                "leafUnit",
                "leafMetric",
                "blank",
                "leafFilters",
                "field",
                "mismatch",
                "aggregate",
                "trend",
                "start",
                "end",
                "table",
                "otherFilter",
                "unconfirmed",
                "difference"
            })
    void rejectsInvalidScalarInputs(String mode) {
        var basis = orderBasis();
        // 先提供完整的业务日和度量依赖，只改变本条用例需要检验的约束。
        basis.facts()
                .get("80")
                .setDependencies(List.of(
                        new GovernanceTargetVO("1", "COLUMN", "13"), new GovernanceTargetVO("1", "COLUMN", "16")));
        var amount = basis.fields().get("13");
        var date = basis.fields().get("16");
        var rules = (ObjectNode) basis.facts().get("80").getContent().path("metricRules");
        rules.put("dateMode", "BUSINESS_DAY")
                .put("dateFieldId", "16")
                .put("unitMode", "FIXED")
                .put("unit", "元");
        var day = new TimeSelection(date, "DAY", "2026-01-02", "2026-01-02", false);
        var altered = new TimeSelection(
                "table".equals(mode) ? basis.fields().get("21") : date,
                "trend".equals(mode) ? "TREND" : "DAY",
                "start".equals(mode) ? "2026-01-01" : day.start(),
                "end".equals(mode) ? "2026-01-03" : day.end(),
                false);
        var first = new QueryProtocol.Operand("订单金额", "SUM", amount, "date".equals(mode) ? null : day, "元", List.of());
        var filter = new Condition(
                "otherFilter".equals(mode)
                        ? basis.fields().get("21")
                        : basis.fields().get("18"),
                "A");
        var second = new QueryProtocol.Operand(
                "leafMetric".equals(mode) ? null : "blank".equals(mode) ? "" : "订单金额",
                "aggregate".equals(mode) ? "VALUES" : "SUM",
                "field".equals(mode) ? null : "mismatch".equals(mode) ? date : amount,
                "secondDate".equals(mode) ? null : altered,
                "leafUnit".equals(mode) ? null : "元",
                "leafFilters".equals(mode)
                        ? null
                        : Set.of("unconfirmed", "otherFilter").contains(mode) ? List.of(filter) : List.of());
        var proposal = new Plan(
                "READY",
                null,
                "1",
                "operation".equals(mode) ? "VALUES" : "TOTAL_DIFFERENCE",
                null,
                "unit".equals(mode) ? null : "invalidUnit".equals(mode) ? "" : "元",
                "fields".equals(mode) ? List.of(amount) : List.of(amount, amount),
                "filters".equals(mode) ? List.of(filter) : List.of(),
                "time".equals(mode) ? day : null,
                "group".equals(mode) ? new Grouping(amount, null, null) : null,
                null,
                "factor".equals(mode) ? 100 : null,
                "size".equals(mode) ? List.of(first) : List.of(first, second));
        if ("difference".equals(mode)) {
            // 相同的两个标量分支在物理层也必须保持两段独立的日期参数。
            var compiled = new QuerySql().compile(basis, proposal, false, "sales");
            assertThat(compiled.sql()).contains(" - ");
            assertThat(compiled.parameters()).hasSize(2);
            return;
        }
        assertThatThrownBy(() -> new QuerySql().compile(basis, proposal, true, "sales"))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 临时汇总的列、日期和分组不能跨越获准的单一物理对象。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "missing",
                "other",
                "blank",
                "permission",
                "text",
                "time",
                "month",
                "filter",
                "group",
                "numeric",
                "ok"
            })
    void validatesTemporaryProjection(String mode) {
        var basis = orderBasis();
        String id = "text".equals(mode) ? "15" : "13";
        var body = JsonMapper.builder()
                .build()
                .createObjectNode()
                .put("businessName", "业务量")
                .put("usageRule", "permission".equals(mode) ? "" : "SUM")
                .put("unit", "元");
        basis.facts()
                .put(
                        "COLUMN:" + id,
                        new GovernanceFactVO(
                                new GovernanceTargetVO("1", "COLUMN", id), id, 1, "10", "业务量", body, List.of()));
        var amount = basis.fields().get(id);
        var day = new TimeSelection(
                basis.fields().get("16"),
                "month".equals(mode) ? "MONTH_COMPARE" : "DAY",
                "2026-01-01",
                "month".equals(mode) ? "2026-02-01" : "2026-01-01",
                false);
        var cross = basis.fields().get("21");
        var local = basis.fields().get("15");
        var filter = new Condition("filter".equals(mode) ? cross : local, "1");
        var proposal = new Plan(
                "READY",
                null,
                "1",
                "FIELD_SUM",
                "业务量",
                "missing".equals(mode) ? null : "other".equals(mode) ? "千克" : "blank".equals(mode) ? "" : "元",
                List.of(amount),
                List.of(filter),
                "time".equals(mode) ? null : day,
                new Grouping("group".equals(mode) ? cross : local, null, null));
        var sql = new QuerySql();
        if ("ok".equals(mode)) {
            // 允许同表已核实的列和条件。
            assertThat(sql.compile(basis, proposal, true, "sales").sql()).contains("GROUP BY");
        } else if ("numeric".equals(mode)) {
            // 数值度量不能充当名称核实的文本列。
            assertThatThrownBy(() -> sql.memberStatement(basis, amount, true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        } else {
            assertThatThrownBy(() -> sql.compile(basis, proposal, true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 分析图的完整分母在数据库截取前形成，原始名称始终作为参数。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void compilesGroupedCalendarGraph(boolean mysql) {
        var basis = orderBasis();
        var metric = basis.facts().get("80");
        var rules = (ObjectNode) metric.getContent().path("metricRules");
        rules.put("dateMode", "BUSINESS_DAY")
                .put("dateFieldId", "16")
                .put("unitMode", "FIXED")
                .put("unit", "元");
        metric.setDependencies(
                List.of(new GovernanceTargetVO("1", "COLUMN", "13"), new GovernanceTargetVO("1", "COLUMN", "16")));
        var day = new TimeSelection(basis.fields().get("16"), "TREND", "2026-01-01", "2026-03-31", false);
        var label = basis.fields().get("15");
        var amount = basis.fields().get("13");
        var filters = List.of(new Condition(basis.fields().get("18"), "paid"));
        var input = new QueryProtocol.Operand("订单金额", "SUM", amount, day, "元", filters);
        var steps = List.of(
                new QueryProtocol.AnalysisStep("SHARE", 0, null, null),
                new QueryProtocol.AnalysisStep("TOP", 1, null, 2));
        var program = new QueryProtocol.Program(List.of("订单金额"), "MONTH", steps, 0, false);
        var plan = new Plan(
                "READY",
                null,
                "1",
                "ANALYSIS",
                null,
                "%",
                List.of(amount),
                filters,
                null,
                new Grouping(label, null, null),
                null,
                null,
                List.of(input),
                program);
        var compiled = new QuerySql().compile(basis, plan, mysql, "sales");
        assertThat(compiled.sql())
                .contains("WITH agg0", mysql ? "DATE_FORMAT" : "TO_CHAR", "member_key")
                .doesNotContain("LIMIT", "paid");
        assertThat(compiled.parameters()).hasSize(3).contains("paid");
        assertThat(compiled.projection()).contains(amount, label, day.field());
        var compiler = new QuerySql();
        var changes = new QueryProtocol.Changes(
                "GIVEN", "TOTAL", null, day.start(), day.end(), null, "ANALYSIS", null, program, null);
        QueryWorker.requireOrigin(plan, changes, false);
        assertThatThrownBy(() -> QueryWorker.requireOrigin(plan, changes, true)).isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> QueryWorker.requireOrigin(plan, null, false)).isInstanceOf(QueryFailure.class);
        var other = new QueryProtocol.Changes("UNSET", "TOTAL", null, null, null, null, "VALUE", null);
        assertThatThrownBy(() -> QueryWorker.requireOrigin(plan, other, false)).isInstanceOf(QueryFailure.class);
        for (var malformed : List.of(
                new Plan(
                        "READY",
                        null,
                        "1",
                        "SUM",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        List.of(input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        null,
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        List.of(),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        java.util.Collections.nCopies(5, input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        List.of(input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        List.of(input),
                        new QueryProtocol.Program(
                                List.of("订单金额"), "MONTH", java.util.Collections.nCopies(25, steps.get(0)), 0, false)),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        day,
                        null,
                        null,
                        null,
                        List.of(input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        1,
                        List.of(input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        null,
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        List.of(input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元".repeat(33),
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        List.of(input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        new Grouping(label, "DESC", 1),
                        null,
                        null,
                        List.of(input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        new Grouping(label, "ASC", null),
                        null,
                        null,
                        List.of(input),
                        program),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "ANALYSIS",
                        null,
                        "元",
                        List.of(amount),
                        filters,
                        null,
                        null,
                        null,
                        null,
                        java.util.Collections.singletonList(null),
                        program))) {
            // 最外层的任意排序、截断或外来修饰都不能先于计算图生效。
            assertThatThrownBy(() -> compiler.compile(basis, malformed, mysql, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
        for (var wrong : List.of(
                new QueryProtocol.Operand("其他", "SUM", amount, day, "元", filters),
                new QueryProtocol.Operand("订单金额", "AVG", amount, day, "元", filters),
                new QueryProtocol.Operand("订单金额", "SUM", label, day, "元", filters),
                new QueryProtocol.Operand("订单金额", "SUM", amount, null, "元", filters),
                new QueryProtocol.Operand("订单金额", "SUM", amount, day, null, filters),
                new QueryProtocol.Operand("订单金额", "SUM", amount, day, "件", filters),
                new QueryProtocol.Operand("订单金额", "SUM", amount, day, "元", List.of()),
                new QueryProtocol.Operand("订单金额", "SUM", amount, day, "元", null))) {
            // 更换度量来源、日期、单位、操作或移除条件均不允许进入 JDBC。
            var invalid = new Plan(
                    "READY",
                    null,
                    "1",
                    "ANALYSIS",
                    null,
                    "%",
                    List.of(amount),
                    filters,
                    null,
                    null,
                    null,
                    null,
                    List.of(wrong),
                    program);
            assertThatThrownBy(() -> compiler.compile(basis, invalid, mysql, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
        for (var wrong : List.of(
                new QueryProtocol.Program(List.of(), "DAY", steps, 0, false),
                new QueryProtocol.Program(List.of("订单金额"), "DAY", List.of(), 0, false),
                new QueryProtocol.Program(List.of("订单金额"), "INVALID", steps, 0, false),
                new QueryProtocol.Program(List.of("订单金额"), "TOTAL", steps, 0, false))) {
            // 只允许输入分支与时间轴相符的计算图。
            var invalid = new Plan(
                    "READY",
                    null,
                    "1",
                    "ANALYSIS",
                    null,
                    "%",
                    List.of(amount),
                    filters,
                    null,
                    null,
                    null,
                    null,
                    List.of(input),
                    wrong);
            assertThatThrownBy(() -> compiler.compile(basis, invalid, mysql, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
        var totalTime = new TimeSelection(day.field(), "RANGE", day.start(), day.end(), false);
        var total = new QueryProtocol.Operand("订单金额", "SUM", amount, totalTime, "元", filters);
        var difference = new QueryProtocol.Program(
                List.of("订单金额", "订单金额"),
                "TOTAL",
                List.of(new QueryProtocol.AnalysisStep("SUBTRACT", 0, 1, null)),
                0,
                false);
        var values = new Plan(
                "READY",
                null,
                "1",
                "ANALYSIS",
                null,
                "元",
                List.of(amount, amount),
                filters,
                null,
                null,
                null,
                null,
                List.of(total, total),
                difference);
        assertThat(compiler.compile(basis, values, mysql, "sales").sql()).contains("UNION ALL", "NULL, NULL");
    }

    /**
     * 字段计算只能使用该列已发布的运算，调用方不能通过切换模板扩大资格。
     */
    @ParameterizedTest
    @ValueSource(strings = {"AVG", "MIN", "MAX", "COUNT", "COUNT_DISTINCT"})
    void fieldAggregationMatchesPublishedGrant(String allowed) {
        var content = JsonMapper.builder()
                .build()
                .createObjectNode()
                .put("businessName", "采样值")
                .put("usageRule", allowed)
                .put("unit", "件");
        var basis = orderBasis();
        basis.facts()
                .put(
                        "COLUMN:13",
                        new GovernanceFactVO(
                                new GovernanceTargetVO("1", "COLUMN", "13"), "13", 1, "10", "样本值", content, List.of()));
        var time = new TimeSelection(basis.fields().get("16"), "DAY", "2026-03-01", "2026-03-01", false);
        var inputs = List.of(basis.fields().get("13"));
        var plan = new Plan("READY", null, "1", "FIELD_" + allowed, "采样值", "件", inputs, List.of(), time);
        var compiled = new QuerySql().compile(basis, plan, true, "sales");
        assertThat(compiled.sql()).contains(allowed.equals("COUNT_DISTINCT") ? "COUNT(DISTINCT" : allowed + "(");
        var unapproved = new Plan("READY", null, "1", "FIELD_SUM", "采样值", "件", inputs, List.of(), time);
        assertThatThrownBy(() -> new QuerySql().compile(basis, unapproved, true, "sales"))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 快照、历史区间和期初齐全的流水必须用各自的受控编译模板。
     */
    @ParameterizedTest
    @ValueSource(strings = {"SNAPSHOT", "VERSION", "DELTA"})
    void approvedStateProfiles(String mode) {
        // 版本表有两个日期，不能把专用时钟混入普通单业务日的关联样例。
        var table = orderTable(
                1,
                "ledger",
                "TABLE",
                List.of(),
                orderColumn(13, "value", "decimal"),
                orderColumn(103, "entity", "bigint"),
                orderColumn(16, "start_day", "date"),
                orderColumn(116, "expires_on", "date"));
        var columns = table.entry().columns().stream()
                .collect(
                        Collectors.toMap(col -> Long.toString(col.columnId()), col -> new Field("ledger", col.name())));
        var basis = new Basis(
                null,
                null,
                0,
                "状态",
                Map.of("ledger", table),
                columns,
                new HashMap<>(),
                columns.values().stream().collect(Collectors.toMap(field -> field, Field::column)));
        var roles =
                switch (mode) {
                    case "SNAPSHOT" -> List.of("SNAPSHOT", "ENTITY_KEY", "OBSERVED_DAY");
                    case "VERSION" -> List.of("VERSION", "ENTITY_KEY", "VALID_FROM", "VALID_TO");
                    default -> List.of("DELTA", "ENTITY_KEY", "EVENT_DAY");
                };
        var ids = List.of("13", "103", "16", "116");
        for (int i = 0; i < roles.size(); i++) {
            // 每个输入都有独立确认的角色。
            var content = JsonMapper.builder()
                    .build()
                    .createObjectNode()
                    .put("usageRule", roles.get(i))
                    .put("unit", "件");
            basis.facts()
                    .put(
                            "COLUMN:" + ids.get(i),
                            new GovernanceFactVO(
                                    new GovernanceTargetVO("1", "COLUMN", ids.get(i)),
                                    ids.get(i),
                                    1,
                                    "10",
                                    "数量",
                                    content,
                                    List.of()));
        }
        var time = new TimeSelection(basis.fields().get("16"), mode, "2026-03-01", "2026-03-04", false);
        var fields =
                ids.subList(0, roles.size()).stream().map(basis.fields()::get).toList();
        var average = new Plan("READY", null, "1", "STATE_AVG", "余额", "件", fields, List.of(), time);
        var end = new Plan("READY", null, "1", "STATE_END", "余额", "件", fields, List.of(), time);
        var sql = new QuerySql();
        var change =
                new QueryProtocol.Changes("GIVEN", "TOTAL", null, time.start(), time.end(), null, "STATE_END", null);
        QueryWorker.requireOrigin(end, change, false);
        assertThatThrownBy(() -> QueryWorker.requireOrigin(average, change, false))
                .isInstanceOf(QueryFailure.class);
        var operand = new QueryProtocol.Operand("数量", "SUM", fields.get(0), time, "件", List.of());
        var extra = new QueryProtocol.Program(
                List.of("数量"), "TOTAL", List.of(new QueryProtocol.AnalysisStep("TOTAL", 0, null, null)), 0, false);
        for (var malformed : List.of(
                new Plan("READY", null, "1", "STATE_END", "余额", "件", null, List.of(), time),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "STATE_END",
                        "余额",
                        "件",
                        java.util.Collections.nCopies(5, fields.get(0)),
                        List.of(),
                        time),
                new Plan(
                        "READY", null, "1", "STATE_END", "余额", "件", fields, List.of(), time, null, null, 3, null, null),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "STATE_END",
                        "余额",
                        "件",
                        fields,
                        List.of(),
                        time,
                        null,
                        null,
                        null,
                        List.of(operand),
                        null),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "STATE_END",
                        "余额",
                        "件",
                        fields,
                        List.of(),
                        time,
                        null,
                        null,
                        null,
                        null,
                        extra),
                new Plan("READY", null, "1", "STATE_END", "余额", null, fields, List.of(), time),
                new Plan("READY", null, "1", "STATE_END", "余额", "", fields, List.of(), time))) {
            // 观察日模式不能同时输入其他图、倍率、非法单位或未知角色。
            assertThatThrownBy(() -> sql.compile(basis, malformed, true, "sales"))
                    .isInstanceOf(QueryFailure.class);
        }
        var output = sql.compile(basis, average, true, "sales");
        assertThat(output.parameters()).hasSize(4);
        assertThat(output.sql())
                .contains("COUNT(DISTINCT", "LEFT JOIN", "GROUP BY")
                .doesNotContain("2026-03");
        assertThat(sql.compile(basis, end, false, "sales").parameters()).hasSize(1);
        if ("VERSION".equals(mode)) {
            // 左闭右开，失效日不再参与。
            assertThat(output.sql()).contains("expires_on", "IS NULL", " > d.day_key");
        }
        for (var wrong : List.of(
                new TimeSelection(time.field(), mode, time.end(), time.start(), false),
                new TimeSelection(time.field(), mode, time.start(), "2028-09-01", false),
                new TimeSelection(time.field(), "INVALID", time.start(), time.end(), false),
                new TimeSelection(
                        time.field(),
                        switch (mode) {
                            case "VERSION" -> "DELTA";
                            case "DELTA" -> "SNAPSHOT";
                            default -> "VERSION";
                        },
                        time.start(),
                        time.end(),
                        false),
                new TimeSelection(fields.get(0), mode, time.start(), time.end(), false))) {
            // 日期倒置、跨度过大、角色错配和伪时钟都不能读取源库。
            var invalid = new Plan("READY", null, "1", "STATE_END", "余额", "件", fields, List.of(), wrong);
            assertThatThrownBy(() -> sql.compile(basis, invalid, true, "sales")).isInstanceOf(QueryFailure.class);
        }
        for (var invalid : List.of(
                new Plan("READY", null, "1", "STATE_END", "余额", "件", fields, List.of(), null),
                new Plan("READY", null, "1", "STATE_END", "余额", "件", fields.subList(0, 2), List.of(), time),
                new Plan("READY", null, "1", "STATE_END", "余额", "个", fields, List.of(), time),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "STATE_END",
                        "余额",
                        "件",
                        fields,
                        List.of(new Condition(fields.get(1), "1")),
                        time),
                new Plan(
                        "READY",
                        null,
                        "1",
                        "STATE_END",
                        "余额",
                        "件",
                        fields,
                        List.of(),
                        time,
                        new Grouping(fields.get(1), null, null)))) {
            assertThatThrownBy(() -> sql.compile(basis, invalid, true, "sales")).isInstanceOf(QueryFailure.class);
        }
        basis.facts().remove("COLUMN:103");
        assertThatThrownBy(() -> sql.compile(basis, average, true, "sales")).isInstanceOf(QueryFailure.class);
    }
}
