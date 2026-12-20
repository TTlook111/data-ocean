package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryCorpus.Table;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Grouping;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.QueryGoal;
import com.dataocean.module.query.service.QueryProtocol.RequestedTerm;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;
import com.dataocean.module.query.service.QuerySql.ValueComparison;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 用户范围应用实际字段上的追加、替换和撤销语义。
 */
class QueryRequestedScopeTest {

    /**
     * 只有完整分组映射能拆分一整串枚举，未核实的成员不能静默丢弃。
     */
    @Test
    void bindsGroupedEnumerationOnlyWithCompleteEvidence() {
        var basis = orderStatus();
        var plan = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "金额",
                "元",
                List.of(new Field("orders", "amount")),
                List.of(),
                null,
                new Grouping(PAY, null, null));
        var value = "未支付、已退款";
        var term = new RequestedTerm(value, value, null, "INCLUDE").from("QUESTION");
        ValueComparison exact = (source, field, left, right) -> left.equals(right);
        var scope = QueryRequestedScope.resolve(List.of(basis), plan, List.of(term), value, null, exact);
        assertThat(scope.conditions()).containsExactly(new Condition(PAY, "UNPAID"), new Condition(PAY, "REFUNDED"));
        var unknown = value + "和未知";
        var incomplete = new RequestedTerm(unknown, unknown, null, "INCLUDE").from("QUESTION");
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(incomplete), unknown, null, exact))
                .isNull();

        // 明确要求全体时，用于说明范围的例子不能成为唯一等值条件。
        var whole = "未支付也包括在内";
        var goal = new QueryGoal("金额", null, null, null, null, null, null, null, null, whole, null);
        var sql = new QuerySql();
        var draft = sql.withTime(plan, List.of(new Condition(PAY, "UNPAID")), null);
        assertThat(sql.groundIndependentFilters(basis, draft, whole, LocalDate.now(), goal)
                        .filters())
                .isEmpty();
        assertThat(sql.groundIndependentFilters(basis, draft, "未支付", LocalDate.now(), null)
                        .filters())
                .containsExactly(new Condition(PAY, "UNPAID"));
    }

    /**
     * 已执行范围的撤销必须精确命中旧列，不能将不存在的条件当作成功编辑。
     */
    @Test
    void appliesOnlyGroundedHistoricalChanges() {
        var basis = orderStatus();
        var question = "撤销支付状态的限制";
        var existing = new Condition(PAY, "UNPAID");
        var plan = new Plan(
                "READY", null, "1", "SUM", "金额", "元", List.of(new Field("orders", "amount")), List.of(existing));
        var clear = new RequestedTerm(question, null, "支付状态", null, "QUESTION", "REMOVE");
        var sql = new QuerySql();
        ValueComparison exact = (b, f, left, right) -> left.equals(right);
        var scope = QueryRequestedScope.resolve(List.of(basis), plan, List.of(clear), question, null, exact);
        assertThat(scope.validChange(plan)).isTrue();
        assertThat(scope.validChange(sql.withTime(plan, List.of(), null))).isFalse();
        assertThat(scope.apply(sql, basis, plan).filters()).isEmpty();
        // 状态和属性名粘在一起时用两段已发布信息交叉验证，保留排除方向。
        var exclude = new RequestedTerm("排除未支付支付状态", "未支付支付状态", null, "EXCLUDE", "QUESTION", null);
        var other = QueryRequestedScope.resolve(List.of(basis), plan, List.of(exclude), exclude.phrase(), null, exact);
        assertThat(other.conditions()).containsExactly(new Condition(PAY, "UNPAID", true));
    }

    /**
     * 其它答复不能遮住先前已解决的缺项，也不能借用该维度的短答资格。
     */
    @Test
    void keepsReplyBoundToItsActualPrompt() {
        var terms = new ArrayList<RequestedTerm>();
        var value = new RequestedTerm("东站", "东站", null, "INCLUDE", null, "APPEND", "东站");
        var answer = new QueryProtocol.Intent("东站", List.of(value), false, null, null, true);
        var prompt = QueryEvidenceRetrieval.dimensionPrompt("站点");
        var correct = new QueryProtocol.Clarification("1", prompt, "东站", answer, null);
        var unrelated = new QueryProtocol.Clarification("2", "哪条线路？", "东站", answer, null);
        QueryEvidenceRetrieval.addTerms(terms, answer, "白班；", "站点", correct);
        QueryEvidenceRetrieval.addTerms(terms, answer, "白班；东站；", "站点", unrelated);
        assertThat(terms.get(0).through()).isEqualTo("白班；东站");
        assertThat(QueryRequestedScope.answersReference(terms.get(0), "白班；东站；东站", "站点", false))
                .isTrue();
        assertThat(QueryRequestedScope.answersReference(terms.get(1), "白班；东站；东站", "站点", false))
                .isFalse();
        assertThat(QueryRequestedScope.answersReference(terms.get(0), "白班；东站；东站", "线路", false))
                .isFalse();
    }

    /**
     * 只有唯一且不属于结果维度的空条件才可原位补值。
     */
    @Test
    void identifiesOneMissingDimensionWithoutReaskingKnownValues() {
        var question = "查指定区域内白班的产量";
        var missing = new RequestedTerm(question, null, "区域", "INCLUDE");
        var shift = new RequestedTerm(question, "白班", null, "INCLUDE");
        var intent = new QueryProtocol.Intent(question, List.of(missing, shift), true, "SCOPE", null);
        assertThat(QueryEvidenceRetrieval.missingDimension(question, intent)).isEqualTo("区域");
        var grouped = new QueryProtocol.Intent(
                question, List.of(missing), true, "SCOPE", null, null, new QueryGoal("产量", "区域", null, null, null));
        assertThat(QueryEvidenceRetrieval.missingDimension(question, grouped)).isNull();
        assertThat(QueryEvidenceRetrieval.missingDimension("另一个问题", intent)).isNull();
        assertThat(QueryEvidenceRetrieval.missingDimension(
                        question, new QueryProtocol.Intent(question, List.of(missing, missing), true, "SCOPE", null)))
                .isNull();
    }

    /**
     * 同一物理条件的完整短语和别名不能同时占据分子与外层筛选。
     */
    @Test
    void requiresSamePublishedCodeForRepeatedSubset() {
        var basis = orderStatus();
        var status = (ObjectNode)
                basis.fact("COLUMN", 15L).getContent().path("valueMappings").get(3);
        status.put("queryAliases", "已退款的交易");
        var question = "所有交易中已退款的交易占比";
        var term = new RequestedTerm(question, "已退款", null, "INCLUDE").from("QUESTION");
        var plan = new Plan(
                "READY", null, "1", "COUNT_SHARE", "退款率", "%", List.of(new Field("orders", "id"), PAY), List.of());
        var goal = new QueryGoal(null, null, null, "已退款的交易", null);
        assertThat(QueryRequestedScope.repeatsScopeRole(List.of(basis), plan, term, goal, question))
                .isTrue();
        status.remove("queryAliases");
        assertThat(QueryRequestedScope.repeatsScopeRole(List.of(basis), plan, term, goal, question))
                .isFalse();
    }

    /**
     * 对已有等值条件的短追问必须先核对映射，缺少名单或缺少历史时不能猜测。
     */
    @Test
    void allowsLookingUpShortValueBeforeAskingForMembers() {
        var plan = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "金额",
                "元",
                List.of(new Field("orders", "amount")),
                List.of(new Condition(PAY, "PAID")));
        var memory = new QueryProtocol.Memory(
                null, List.of(new QueryProtocol.MemoryTurn("prior", "查询", null, plan)), List.of());
        var intent = new QueryProtocol.Intent("追问", List.of(), true, "MEMBERS", null);
        assertThat(QueryEvidenceRetrieval.canResolvePreviousValue("那未支付呢？", null, memory, intent))
                .isTrue();
        assertThat(QueryEvidenceRetrieval.canResolvePreviousValue("那未支付呢？", "未支付", memory, intent))
                .isFalse();
        assertThat(QueryEvidenceRetrieval.canResolvePreviousValue(
                        "那未支付呢？", null, new QueryProtocol.Memory(null, List.of(), List.of()), intent))
                .isFalse();
    }

    /**
     * 只有同一维度上的明确替换才能消解首轮未绑定的占位，不能误删其他条件或排除项。
     */
    @Test
    void appliesVerifiedReplacementToUnresolvedDimension() {
        var basis = orderStatus();
        var plan = new Plan("READY", null, "1", "SUM", "金额", "元", List.of(new Field("orders", "amount")), List.of());
        var original = "查指定的一种支付状态";
        var value = "一种支付状态";
        var answer = "已退款";
        var missing = new RequestedTerm(original, value, null, "INCLUDE").from("QUESTION");
        var replacement = new RequestedTerm(answer, answer, null, "INCLUDE", "SUPPLEMENT", "REPLACE", answer);
        ValueComparison exact = (b, f, left, right) -> left.equals(right);
        var scope = QueryRequestedScope.resolve(
                List.of(basis), plan, List.of(missing, replacement), original, answer, exact);
        assertThat(scope).isNotNull();
        assertThat(scope.terms()).containsExactly(missing, replacement);
        assertThat(scope.conditions()).containsExactly(new Condition(PAY, "REFUNDED"));
        // 未回答、普通追加、其他列和负向限制均不得被这条规则放宽。
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(missing), original, null, exact))
                .isNull();
        var appended = new RequestedTerm(answer, answer, null, "INCLUDE", "SUPPLEMENT", "APPEND", answer);
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis), plan, List.of(missing, appended), original, answer, exact))
                .isNull();
        var different = new RequestedTerm("指定一个区域", "一个区域", null, "INCLUDE").from("QUESTION");
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis), plan, List.of(different, replacement), different.phrase(), answer, exact))
                .isNull();
        var exclusion = new RequestedTerm(original, value, null, "EXCLUDE").from("QUESTION");
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis), plan, List.of(exclusion, replacement), original, answer, exact))
                .isNull();
    }

    /**
     * 名单按已确认的列和值去重。原文重复的同一成员不能凭两个写法凑足要求数量。
     */
    @Test
    void marksOnlyACompleteSetOfBoundMembers() {
        var question = "统计两种支付状态合计";
        var supplement = "支付状态是未支付、已退款、未支付";
        var plan = new Plan("READY", null, "1", "SUM", "金额", "元", List.of(new Field("orders", "amount")), List.of());
        var terms = List.of(
                new RequestedTerm(supplement, "未支付", "支付状态", "INCLUDE", "SUPPLEMENT", "APPEND", "支付状态是未支付"),
                new RequestedTerm(supplement, "已退款", "支付状态", "INCLUDE", "SUPPLEMENT", "APPEND", "支付状态是未支付、已退款"),
                new RequestedTerm(supplement, "未支付", "支付状态", "INCLUDE", "SUPPLEMENT", "APPEND", supplement));
        var scope = QueryRequestedScope.resolve(
                List.of(orderStatus()),
                plan,
                terms,
                question,
                supplement,
                (source, field, first, second) -> first.equals(second));
        assertThat(scope.withMembers(3)).isNull();
        assertThat(scope.withMembers(2).conditions())
                .containsExactlyInAnyOrder(
                        new Condition(PAY, "UNPAID", null, true), new Condition(PAY, "REFUNDED", null, true));
        assertThat(scope.conditions()).allMatch(condition -> condition.member() == null);
    }

    /**
     * 已确认的分组属性只决定展示维度，不能因模型重复输出而过滤成零行。
     */
    @Test
    void separatesGroupingFromLiteralSelection() {
        var basis = orderStatus();
        var compiler = new QuerySql();
        var day = LocalDate.of(2026, 12, 6);
        var question = "2026年11月各支付状态的平均处理时长";
        var average = "2026年11月各支付状态平均每次处理时长";
        var value = "各支付状态";
        var term = new RequestedTerm(question, value, null, "INCLUDE");
        var phantom = new Condition(PAY, value);
        var group = new Grouping(PAY, null, null);
        var plan = new Plan(
                "READY",
                null,
                "1",
                "SUM_PER_DISTINCT",
                "平均处理时长",
                "分钟/次",
                List.of(new Field("orders", "minutes"), new Field("orders", "id")),
                List.of(phantom),
                null,
                group);
        var scope = QueryRequestedScope.resolve(
                List.of(basis),
                plan,
                List.of(term),
                question,
                null,
                (source, field, first, second) -> first.equals(second));
        assertThat(scope.conditions()).isEmpty();
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis),
                                plan,
                                List.of(new RequestedTerm(average, value, null, "INCLUDE")),
                                average,
                                null,
                                (source, field, first, second) -> first.equals(second))
                        .conditions())
                .isEmpty();
        // 目标维度不依赖后面的“平均每次”表达，绑定到其他列或丢失分组都不能交付。
        var candidate = mock(QueryCandidate.class);
        when(candidate.basis()).thenReturn(basis);
        when(candidate.plan()).thenReturn(plan);
        var goal = new QueryGoal("处理时长", "支付状态", null, null, null);
        // 原问和规划同时重复分组角色时都不允许把它变成同列的等值筛选。
        var repeated = new Condition(PAY, "支付状态");
        var grouped = compiler.withTime(plan, List.of(repeated), null);
        assertThat(compiler.groundIndependentFilters(basis, grouped, question, day, goal)
                        .filters())
                .isEmpty();
        var repeatedTerm = new RequestedTerm(question, "支付状态", null, "INCLUDE").from("QUESTION");
        assertThat(QueryRequestedScope.repeatsScopeRole(List.of(basis), grouped, repeatedTerm, goal, question))
                .isTrue();
        assertThat(QueryRequestedScope.structuralValue(List.of(basis), grouped, goal, question + "，支付状态", "支付状态"))
                .isFalse();
        assertThat(QueryMetricOutput.agreesWithQuestion(average, candidate, List.of(basis), goal))
                .isTrue();
        var noGroup = new Plan("READY", null, "1", "SUM_PER_DISTINCT", "平均处理时长", "分钟/次", plan.fields(), List.of());
        when(candidate.plan()).thenReturn(noGroup);
        assertThat(QueryMetricOutput.agreesWithQuestion(question, candidate, List.of(basis), goal))
                .isFalse();
        assertThat(QueryMetricOutput.agreesWithQuestion("处理时长", candidate, List.of(basis), goal))
                .isTrue();
        assertThat(QueryMetricOutput.agreesWithQuestion(
                        "各区域汇总", candidate, List.of(basis), new QueryGoal(null, "区域", null, null, null)))
                .isTrue();
        assertThat(QueryMetricOutput.agreesWithQuestion("按支付状态汇总", candidate, List.of(basis), null))
                .isFalse();
        assertThat(compiler.groundIndependentFilters(basis, plan, question, day).filters())
                .isEmpty();
        assertThat(QueryRequestedScope.describesGroup(List.of(basis), plan, "按各地区汇总", "各地区"))
                .isFalse();
        assertThat(QueryRequestedScope.describesGroup(List.of(basis), plan, "排除各支付状态的平均值", value))
                .isFalse();
        assertThat(QueryRequestedScope.describesGroup(List.of(basis), plan, question, null))
                .isFalse();
        // 同名业务值必须继续按来源编码绑定。
        var content = (ObjectNode) basis.fact("COLUMN", 15L).getContent();
        content.putArray("valueMappings").addObject().put("code", "ALL").put("meaning", value);
        assertThat(compiler.groundIndependentFilters(basis, plan, question, day).filters())
                .containsExactly(phantom);
        var excluded = new Condition(PAY, value, true);
        var other =
                compiler.withTime(plan, List.of(excluded, new Condition(new Field("orders", "other"), "平均处理")), null);
        assertThat(compiler.groundIndependentFilters(basis, other, question, day)
                        .filters())
                .containsExactlyElementsOf(other.filters());
    }

    /**
     * 不同补充动作都指向同一列。
     */
    private static final Field PAY = new Field("orders", "payment_state");

    /**
     * 支付状态原值不依赖模型给出的默认填充。
     */
    private static final Plan PLAN = new Plan("READY", null, "1", "VALUES", null, null, List.of(PAY), List.of());

    /**
     * 聚合所有对象不绑定名为“所有”的值，具体状态和排除条件仍须逐一核实。
     */
    @Test
    void distinguishesWholeDimensionFromLiteralSelection() {
        var basis = orderStatus();
        var plan = new Plan("READY", null, "1", "COUNT_DISTINCT", "订单数", "笔", List.of(PAY), List.of());
        var question = "所有支付状态的订单数合计";
        var supplement = "按所有支付状态合计，排除已退款";
        var all = new RequestedTerm(question, "所有支付状态", null, "INCLUDE");
        var repeat = new RequestedTerm(supplement, "所有", "支付状态", "INCLUDE", "SUPPLEMENT", "REPLACE");
        var excluded = new RequestedTerm(supplement, "已退款", null, "EXCLUDE", "SUPPLEMENT", "APPEND");
        ValueComparison exact = (source, field, left, right) -> left.equals(right);
        var scope = QueryRequestedScope.resolve(
                List.of(basis), plan, List.of(all, repeat, excluded), question, supplement, exact);
        assertThat(scope).isNotNull();
        assertThat(scope.conditions()).containsExactly(new Condition(PAY, "REFUNDED", true));
        // 补充中的年月可直接接全量维度，不要求在“月”后输入逗号。
        var dated = "2026 年 10 月所有支付状态的订单数合计，单位笔";
        var full = new RequestedTerm(dated, "所有支付状态", null, "INCLUDE", "SUPPLEMENT", "APPEND");
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(full), "那10月呢", dated, exact))
                .isNotNull()
                .satisfies(result -> assertThat(result.conditions()).isEmpty());
        // 只有量词而没有可核实维度，不能直接查询全量。
        var incomplete = new RequestedTerm(question, "所有", null, "INCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(incomplete), question, null, exact))
                .isNull();
        // 业务上确有同名值时，已确认映射优先，不得扩大为全量。
        var mapped = orderStatus();
        var column = (ObjectNode) mapped.fact("COLUMN", 15L).getContent();
        column.putArray("valueMappings").addObject().put("code", "GROUP_A").put("meaning", "所有支付状态");
        assertThat(QueryRequestedScope.resolve(List.of(mapped), plan, List.of(all), question, null, exact))
                .isNotNull()
                .satisfies(result -> assertThat(result.conditions()).containsExactly(new Condition(PAY, "GROUP_A")));
        // 无法核对的维度和否定表达均不得被静默忽略。
        for (var phrase : List.of("所有部门合计", "不含所有支付状态", "指定所有支付状态店合计")) {
            var term = new RequestedTerm(phrase, phrase.contains("部门") ? "所有部门" : "所有支付状态", null, "INCLUDE");
            assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(term), phrase, null, exact))
                    .isNull();
        }
    }

    /**
     * 确认的状态名可能含否定字样。肯定查找依靠完整原文及当前发布证据核实。
     */
    @Test
    void keepsAnAffirmativeSelectionOfANegativeNamedState() {
        var basis = orderStatus();
        var mapping = (ObjectNode) basis.fact("COLUMN", 15L).getContent();
        mapping.putArray("valueMappings")
                .addObject()
                .put("code", "LOW")
                .put("meaning", "压力未达标")
                .put("queryAliases", "当前压力未达标");
        var plan = new Plan("READY", null, "1", "VALUES", null, null, List.of(PAY), List.of(new Condition(PAY, "LOW")));
        var question = "哪些设备当前压力未达标";
        var term = new RequestedTerm(question, "未达标", null, "EXCLUDE");
        ValueComparison exact = (source, field, left, right) -> left.equals(right);

        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(term), question, null, exact))
                .isNotNull()
                .satisfies(scope -> assertThat(scope.conditions()).containsExactly(new Condition(PAY, "LOW")));
        // 模型把完整名称的前半段当字段时，仍用单一确认名称覆盖两个相邻片段。
        var split = new RequestedTerm(question, "未达标", "压力", "EXCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(split), question, null, exact))
                .isNotNull()
                .satisfies(scope -> assertThat(scope.conditions()).containsExactly(new Condition(PAY, "LOW")));
        // 明确排除时不能从同一计划的肯定筛选反向推断原意。
        var exclude = "列出设备，排除当前压力未达标";
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis),
                        plan,
                        List.of(new RequestedTerm(exclude, "未达标", null, "EXCLUDE")),
                        exclude,
                        null,
                        exact))
                .isNull();
    }

    /**
     * 指标名加排名档位，只有口径说明与映射共同确认时才能绑定分类列。
     */
    @Test
    void bindsRankBandByConfirmedMetricMeaning() {
        var basis = orderStatus();
        var content = (ObjectNode) basis.fact("COLUMN", 15).getContent();
        content.put("businessName", "销量分档");
        content.put("meaning", "按净销量排名分档");
        content.put("queryAliases", "净销量");
        content.putArray("valueMappings").addObject().put("code", "TOP10").put("meaning", "前十");
        var question = "净销量前十的商品有哪些";
        var term = new RequestedTerm(question, "前十", "净销量", "INCLUDE");
        ValueComparison exact = (source, field, left, right) -> left.equals(right);
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(term), question, null, exact)
                        .conditions())
                .containsExactly(new Condition(PAY, "TOP10"));
        var unknown = "销售额前十的商品有哪些";
        var mismatched = new RequestedTerm(unknown, "前十", "销售额", "INCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(mismatched), unknown, null, exact))
                .isNull();
        var broader = "销量前十的商品有哪些";
        var ambiguous = new RequestedTerm(broader, "前十", "销量", "INCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(ambiguous), broader, null, exact))
                .isNull();
    }

    /**
     * 制造数据源的已治理车间取值也能换条件，并保留班次、两个月和指标。
     */
    @Test
    void replacesOnlyAGovernedDimensionOfThePreviousPlan() {
        var workshop = new Field("production", "workshop_code");
        var shift = new Field("production", "shift_code");
        var volume = new Field("production", "accepted_units");
        var serviceDate = new Field("production", "business_day");
        var basis = categoryBasis(workshop, 28L, "车间", "工单所属车间");
        var content = (ObjectNode) basis.fact("COLUMN", 28L).getContent();
        var mappings = content.putArray("valueMappings");
        mappings.addObject().put("code", "A1").put("meaning", "一车间");
        mappings.addObject().put("code", "B2").put("meaning", "二车间");
        var time = new TimeSelection(serviceDate, "MONTH_COMPARE", "2026-09-01", "2026-11-30", false);
        var prior = new Plan(
                "READY",
                null,
                "1",
                "SUM",
                "合格产量",
                "件",
                List.of(volume),
                List.of(new Condition(workshop, "A1"), new Condition(shift, "NIGHT")),
                time);
        var phrase = QueryRequestedScope.shortFollowupValue("那二车间呢？");

        var replaced = QueryRequestedScope.replacePreviousValue(new QuerySql(), basis, prior, phrase);
        assertThat(replaced)
                .isEqualTo(new Plan(
                        "READY",
                        null,
                        "1",
                        "SUM",
                        "合格产量",
                        "件",
                        List.of(volume),
                        List.of(new Condition(workshop, "B2"), new Condition(shift, "NIGHT")),
                        time));
        assertThat(QueryRequestedScope.replacePreviousValue(new QuerySql(), basis, prior, "三车间"))
                .isNull();

        // 同一业务名称映射到不同编码时，不猜测用户所指的那个值。
        mappings.addObject().put("code", "B3").put("meaning", "二车间");
        assertThat(QueryRequestedScope.replacePreviousValue(new QuerySql(), basis, prior, phrase))
                .isNull();
    }

    /**
     * 已确认的取值别名绑定同一编码，重复补充不增加另一个条件。
     */
    @Test
    void bindsGovernedValueAliasAndDeduplicatesClarification() {
        var basis = orderStatus();
        var content = (ObjectNode) basis.fact("COLUMN", 15L).getContent();
        content.put("businessName", "入账状态");
        content.putArray("valueMappings")
                .addObject()
                .put("code", "POSTED")
                .put("meaning", "已入账")
                .put("queryAliases", "已入账流水");
        var question = "只统计已入账流水，以 10 月为基准";
        var original = new RequestedTerm(question, "已入账流水", null, "INCLUDE");
        var supplement = "入账状态为已入账";
        var clarified = new RequestedTerm(supplement, "已入账", "入账状态", "INCLUDE", "SUPPLEMENT", "APPEND");
        ValueComparison exact = (source, field, left, right) -> left.equals(right);

        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(original), question, null, exact)
                        .conditions())
                .containsExactly(new Condition(PAY, "POSTED"));
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis), PLAN, List.of(original, clarified), question, supplement, exact)
                        .conditions())
                .containsExactly(new Condition(PAY, "POSTED"));

        // 原话包含额外业务限定时，不能把它简化成普通的已入账范围。
        var different = "只统计已入账异常流水";
        var incomplete = new RequestedTerm(different, "已入账异常流水", null, "INCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(incomplete), different, null, exact))
                .isNull();
    }

    /**
     * 日期由服务端独立绑定，来源简称不挤占实际已声明的业务维度。
     */
    @Test
    void preservesRealFiltersButDiscardsGroundedDateAndSourceRepetitions() {
        var day = LocalDate.of(2026, 11, 11);
        var question = "2026-11-11 当天自营商城验收净实收是多少元";
        var date = new RequestedTerm(question, "2026-11-11", null, "INCLUDE");
        var selected = new QueryDates.DateSelection(day, null, null);
        assertThat(QueryRequestedScope.repeatsVerifiedDate(date, selected)).isTrue();
        assertThat(QueryRequestedScope.repeatsVerifiedDate(
                        new RequestedTerm(question, "2026-11-11", "入账日", "INCLUDE"), selected))
                .isFalse();

        var basis = orderStatus();
        var source = mock(Source.class);
        when(source.name()).thenReturn("自营商城验收");
        when(basis.source()).thenReturn(source);
        var plan = new Plan("READY", null, "1", "SUM", "净实收", "元", List.of(PAY), List.of());
        var term = new RequestedTerm(question, "自营商城验收", null, "INCLUDE");
        ValueComparison exact = (catalog, field, left, right) -> left.equals(right);
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(term), question, null, exact)
                        .conditions())
                .isEmpty();

        // 如果同一简称同时是已确认的列值，就保留它的真实筛选含义。
        var content = (ObjectNode) basis.fact("COLUMN", 15L).getContent();
        content.putArray("valueMappings").addObject().put("code", "MALL").put("meaning", "自营商城验收");
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(term), question, null, exact)
                        .conditions())
                .containsExactly(new Condition(PAY, "MALL"));
    }

    /**
     * 已确认文本月份用自然月编码取值，纠正规划附加在同列的日期范围。
     */
    @Test
    void replacesTextMonthRangeWithConfirmedMonthCode() {
        var basis = orderStatus();
        var content = (ObjectNode) basis.fact("COLUMN", 15).getContent();
        content.put("businessName", "统计月份");
        content.put("meaning", "自然月，YYYY-MM 编码");
        var sql = new QuerySql();
        var proposal =
                sql.withTime(PLAN, List.of(), new TimeSelection(PAY, "RANGE", "2026-10-01", "2026-10-31", false));
        var grounded = sql.groundIndependentFilters(basis, proposal, "上个月的明细有哪些？", LocalDate.of(2026, 12, 6));
        assertThat(grounded.time()).isNull();
        assertThat(grounded.filters()).containsExactly(new Condition(PAY, "2026-11"));

        // 模型额外写入另一日期列，但原话只确定文本月份时，优先核实的月份条件。
        var businessDate = new Field(PAY.table(), "posted_day");
        when(basis.labels()).thenReturn(Map.of(PAY, "统计月份", businessDate, "入账日"));
        var draft = sql.withTime(
                PLAN, List.of(), new TimeSelection(businessDate, "DAY", "2026-11-01", "2026-11-30", false));
        var cleaned = sql.groundIndependentFilters(basis, draft, "统计月份等于 2026-11 的明细", LocalDate.of(2026, 12, 6));
        assertThat(cleaned.time()).isNull();
        assertThat(cleaned.filters()).containsExactly(new Condition(PAY, "2026-11"));
        var explicit =
                sql.groundIndependentFilters(basis, draft, "统计月份等于 2026-11，另按入账日核对明细", LocalDate.of(2026, 12, 6));
        assertThat(explicit.time()).isEqualTo(draft.time());
    }

    /**
     * 不同排除项可以保留，替换和撤销只在用户明确授权的维度执行。
     */
    @Test
    void appliesExplicitEditsInSourceOrder() {
        var basis = orderStatus();
        var query = "只统计已支付";
        var paid = new RequestedTerm(query, "已支付", null, "INCLUDE");
        var add = "再排除已退款";
        var exclude = new RequestedTerm(add, "已退款", null, "EXCLUDE", "SUPPLEMENT", "APPEND");
        var replace = "改成未支付";
        var unpaid = new RequestedTerm(replace, "未支付", null, "INCLUDE", "SUPPLEMENT", "REPLACE");
        var remove = "撤销排除已退款";
        var undo = new RequestedTerm(remove, "已退款", null, "EXCLUDE", "SUPPLEMENT", "REMOVE");
        var clear = "支付状态不限";
        var clearRange = new RequestedTerm(clear, null, "支付状态", null, "SUPPLEMENT", "REMOVE");
        ValueComparison comparison =
                (source, field, first, second) -> first.toString().equalsIgnoreCase(second.toString());

        // 追加保留已支付限定，移除单项保留其余范围。
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(paid, exclude), query, add, comparison)
                        .conditions())
                .containsExactly(new Condition(PAY, "PAID"), new Condition(PAY, "REFUNDED", true));
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis),
                                PLAN,
                                List.of(paid, undo, exclude),
                                query,
                                add + "。" + remove,
                                comparison)
                        .conditions())
                .containsExactly(new Condition(PAY, "PAID"));
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(paid, unpaid), query, replace, comparison)
                        .conditions())
                .containsExactly(new Condition(PAY, "UNPAID"));

        // 撤销整列用户条件时，规划复述的旧值及历史计划同列旧值都不会复活。
        var cleared =
                QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(paid, clearRange), query, clear, comparison);
        var compiler = new QuerySql();
        var previous = compiler.withTime(PLAN, List.of(new Condition(PAY, "PAID")), null);
        assertThat(cleared.comparisonPlan(compiler, previous).filters()).isEmpty();
        assertThat(cleared.apply(compiler, basis, previous).filters()).isEmpty();
    }

    /**
     * 编码映射等价依据数据库比较，同一证据片段保留跨行否定上下文。
     */
    @Test
    void bindsEqualCodesAndRejectsDetachedNegation() {
        var basis = orderStatus();
        var phrase = "不要统计下列状态：\n已支付，已退款";
        var term = new RequestedTerm(phrase, "已支付", null, "EXCLUDE");
        ValueComparison insensitive =
                (source, field, first, second) -> first.toString().equalsIgnoreCase(second.toString());
        ValueComparison exact = (source, field, first, second) -> Objects.equals(first, second);

        // 已确认的两个等价编码在绑定阶段只保留一个，源库实际区分时继续澄清。
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(term), phrase, null, insensitive)
                        .conditions())
                .containsExactly(new Condition(PAY, "PAID", true));
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(term), phrase, null, exact))
                .isNull();
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis),
                        PLAN,
                        List.of(new RequestedTerm("已支付", "已支付", null, "INCLUDE")),
                        phrase,
                        null,
                        insensitive))
                .isNull();
    }

    /**
     * 同一句中的不同编辑和重复出现的原话按真实位置执行。
     */
    @Test
    void ordersMixedEditsByTheirVerifiedOccurrences() {
        var basis = orderStatus();
        var question = "只统计已支付";
        var paid = new RequestedTerm(question, "已支付", null, "INCLUDE");
        var change = "改成只统计未支付";
        var clear = "撤销支付状态限制";
        var supplement = change + "。" + clear + "。" + change;
        var add = "再排除已退款";
        var append = new RequestedTerm(add, "已退款", null, "EXCLUDE", "SUPPLEMENT", "APPEND", supplement + "。" + add);
        var reset = new RequestedTerm(clear, null, "支付状态", null, "SUPPLEMENT", "REMOVE", change + "。撤销支付状态");
        var first = new RequestedTerm(change, "未支付", null, "INCLUDE", "SUPPLEMENT", "REPLACE", change);
        var last = new RequestedTerm(change, "未支付", null, "INCLUDE", "SUPPLEMENT", "REPLACE", supplement);
        ValueComparison exact = (source, field, left, right) -> left.equals(right);

        // 末尾替换和首次替换的完整句子相同，模型返回顺序也被打乱。
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis),
                                PLAN,
                                List.of(last, append, paid, reset, first),
                                question,
                                supplement + "。" + add,
                                exact)
                        .conditions())
                .containsExactly(new Condition(PAY, "UNPAID"), new Condition(PAY, "REFUNDED", true));

        // 追加与替换也可同在一个包含逗号的完整句子内。
        var finalClause = change + "，" + add;
        var finalText = supplement + "，" + add;
        var combinedReplace =
                new RequestedTerm(finalClause, "未支付", null, "INCLUDE", "SUPPLEMENT", "REPLACE", supplement);
        var combinedAppend = new RequestedTerm(finalClause, "已退款", null, "EXCLUDE", "SUPPLEMENT", "APPEND", finalText);
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis),
                                PLAN,
                                List.of(combinedAppend, combinedReplace, paid, reset, first),
                                question,
                                finalText,
                                exact)
                        .conditions())
                .containsExactly(new Condition(PAY, "UNPAID"), new Condition(PAY, "REFUNDED", true));
    }

    /**
     * 已经作废的旧值可以有多个编码，只有继续生效时才澄清。
     */
    @Test
    void validatesOnlyValuesThatSurviveEditing() {
        var basis = orderStatus();
        var question = "只统计已支付";
        var paid = new RequestedTerm(question, "已支付", null, "INCLUDE");
        var replace = new RequestedTerm("改成未支付", "未支付", null, "INCLUDE", "SUPPLEMENT", "REPLACE");
        var clear = new RequestedTerm("撤销支付状态限制", null, "支付状态", null, "SUPPLEMENT", "REMOVE");
        var undo = new RequestedTerm("撤销只统计已支付", "已支付", null, "INCLUDE", "SUPPLEMENT", "REMOVE");
        ValueComparison exact = (source, field, left, right) -> left.equals(right);

        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(paid), question, null, exact))
                .isNull();
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis), PLAN, List.of(paid, replace), question, replace.phrase(), exact)
                        .conditions())
                .containsExactly(new Condition(PAY, "UNPAID"));
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis), PLAN, List.of(paid, clear), question, clear.phrase(), exact)
                        .conditions())
                .isEmpty();
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis), PLAN, List.of(paid, undo), question, undo.phrase(), exact)
                        .conditions())
                .isEmpty();
    }

    /**
     * 只确认大写编码时，原话的小写值仍以源列规则绑定及撤销。
     */
    @Test
    void bindsPublishedCodeBySourceEqualityWithoutModelFilter() {
        var basis = orderStatus();
        ((ArrayNode) basis.fact("COLUMN", 15).getContent().path("valueMappings")).remove(1);
        var question = "只统计 paid";
        var paid = new RequestedTerm(question, "paid", null, "INCLUDE");
        var remove = new RequestedTerm("撤销只统计 PAID", "PAID", null, "INCLUDE", "SUPPLEMENT", "REMOVE");
        ValueComparison insensitive =
                (source, field, left, right) -> left.toString().equalsIgnoreCase(right.toString());

        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, List.of(paid), question, null, insensitive)
                        .conditions())
                .containsExactly(new Condition(PAY, "PAID"));
        assertThat(QueryRequestedScope.resolve(
                                List.of(basis), PLAN, List.of(paid, remove), question, remove.phrase(), insensitive)
                        .conditions())
                .isEmpty();
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis),
                        PLAN,
                        List.of(paid),
                        question,
                        null,
                        (source, field, left, right) -> left.equals(right)))
                .isNull();
    }

    /**
     * 多个条件共用完整原句时，各自只绑定自己引用的值。
     */
    @Test
    void sharedSentenceDoesNotMixProductAndPaymentBindings() {
        var basis = orderStatus();
        var sku = new Field("orders", "sku_code");
        var entry = new Entry(
                1,
                1,
                false,
                null,
                List.of(
                        new Column(15, 15, PAY.column(), "varchar", false, "", 1),
                        new Column(16, 16, sku.column(), "varchar", false, "", 2)));
        when(basis.tables())
                .thenReturn(Map.of("orders", new Table(entry, Map.of(PAY.column(), "支付状态", sku.column(), "SKU 编码"))));
        when(basis.labels()).thenReturn(Map.of(PAY, "支付状态", sku, "SKU 编码"));
        var mapping = JsonMapper.builder()
                .build()
                .readTree(
                        """
                {"valueMappings":[{"code":"CODE-900","meaning":"原味燕麦奶","queryAliases":"1升原味燕麦奶；1 L 原味燕麦奶"}]}
                """);
        when(basis.fact("COLUMN", 16L))
                .thenReturn(new GovernanceFactVO(
                        new GovernanceTargetVO("1", "COLUMN", "16"), "16", 1, "1", "商品编码", mapping, List.of()));
        var question = "查1升原味燕麦奶，只统计已支付";
        var terms = List.of(
                new RequestedTerm(question, "1升原味燕麦奶", null, "INCLUDE"),
                new RequestedTerm(question, "已支付", null, "INCLUDE"));
        ValueComparison comparison =
                (source, field, first, second) -> first.toString().equalsIgnoreCase(second.toString());

        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, terms, question, null, comparison)
                        .conditions())
                .containsExactly(new Condition(sku, "CODE-900"), new Condition(PAY, "PAID"));
    }

    /**
     * 原话使用确认过的业务维度名称时，可以识别映射值后的冗余维度词。
     */
    @Test
    void resolvesAConfirmedBusinessDimensionAndItsMappedValue() {
        var basis = orderStatus();
        var fact = basis.fact("COLUMN", 15L);
        fact.setContent(
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
                {"businessName":"订单状态","valueMappings":[{"code":"PAID","meaning":"已支付"}]}
                """));
        var question = "查已支付订单状态的金额";
        var terms = List.of(new RequestedTerm(question, "已支付订单状态", "订单状态", "INCLUDE"));
        ValueComparison comparison = (source, field, first, second) -> first.equals(second);
        assertThat(QueryRequestedScope.resolve(List.of(basis), PLAN, terms, question, null, comparison)
                        .conditions())
                .containsExactly(new Condition(PAY, "PAID"));
    }

    /**
     * 正式字段名和商品业务说法都应落到已发布的同一物理字段和原编码。
     */
    @ParameterizedTest
    @ValueSource(strings = {"品类名称", "商品品类", "品类"})
    void resolvesProductCategoryWordingToTheConfirmedCode(String label) {
        var category = new Field("retail_product", "category_name");
        var basis = categoryBasis(category, 21L, "品类名称", "商品所属业务品类");
        ((ObjectNode) basis.fact("COLUMN", 21L).getContent()).put("queryAliases", "商品品类；品类");
        var plan = new Plan("READY", null, "1", "VALUES", null, null, List.of(category), List.of());
        ValueComparison exact = (source, field, left, right) -> left.equals(right);

        // 规划没有给出筛选，仍应由原话与确认的映射独立绑定。
        var question = "只统计" + label + "为配件的销售额";
        var term = new RequestedTerm(question, "配件", label, "INCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(term), question, null, exact))
                .isNotNull()
                .satisfies(scope ->
                        assertThat(scope.conditions()).containsExactly(new Condition(category, "ACCESSORIES")));
    }

    /**
     * 维度别名只补齐唯一的已确认映射，不能由模型替代字段确认或推断原值。
     */
    @Test
    void keepsCategoryAliasesBoundToUnambiguousGovernedFields() {
        var category = new Field("retail_product", "category_name");
        var inventoryCategory = new Field("inventory_product", "category_name");
        var basis = categoryBasis(category, 21L, "品类名称", "商品所属业务品类");
        var inventory = categoryBasis(inventoryCategory, 22L, "品类名称", "库存商品所属业务品类");
        ((ObjectNode) basis.fact("COLUMN", 21L).getContent()).put("queryAliases", "商品品类");
        ((ObjectNode) inventory.fact("COLUMN", 22L).getContent()).put("queryAliases", "商品品类");
        var plan = new Plan(
                "READY", null, "1", "VALUES", null, null, List.of(category), List.of(new Condition(category, "配件")));
        ValueComparison exact = (source, field, left, right) -> left.equals(right);

        var alias = new RequestedTerm("商品品类为配件", "配件", "商品品类", "INCLUDE");
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis, inventory), plan, List.of(alias), alias.phrase(), null, exact))
                .isNull();

        var different = new RequestedTerm("供应商品类为配件", "配件", "供应商品类", "INCLUDE");
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis), plan, List.of(different), different.phrase(), null, exact))
                .isNull();

        var unmapped = new RequestedTerm("商品品类为办公", "办公", "商品品类", "INCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(unmapped), unmapped.phrase(), null, exact))
                .isNull();

        // 有唯一的精确业务名称时，不用其他来源片段的别名争抢它。
        var actual = categoryBasis(category, 21L, "商品品类", "商品所属业务品类");
        assertThat(QueryRequestedScope.resolve(
                        List.of(actual, inventory), plan, List.of(alias), alias.phrase(), null, exact))
                .isNotNull()
                .satisfies(scope ->
                        assertThat(scope.conditions()).containsExactly(new Condition(category, "ACCESSORIES")));

        // 同名的泛用品类字段如果没有商品含义，不能由商品别名选中。
        var supplier = categoryBasis(category, 21L, "品类名称", "供应商所属采购品类");
        assertThat(QueryRequestedScope.resolve(List.of(supplier), plan, List.of(alias), alias.phrase(), null, exact))
                .isNull();
    }

    /**
     * 原话中的对象简称和完整编码可经同版指标已确认的必填编号字段绑定，不依赖业务类别。
     */
    @ParameterizedTest
    @CsvSource({"商品,库存商品编号", "设备,作业设备标识", "customer,Customer ID"})
    void bindsObjectShorthandToTheConfirmedRequiredIdentifier(String label, String identifier) {
        var quantity = new Field("measurements", "quantity");
        var code = new Field("measurements", "entity_code");
        ValueComparison exact = (source, field, left, right) -> left.equals(right);

        String value = "XQ-018A";
        String question = label + " " + value + " 的总量";
        var basis = identifierBasis(30, identifier, true);
        var plan =
                new Plan("READY", null, "1", "SUM", "总量", null, List.of(quantity), List.of(new Condition(code, value)));
        var term = new RequestedTerm(question, value, label, "INCLUDE");

        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(term), question, null, exact))
                .isNotNull()
                .satisfies(scope -> assertThat(scope.conditions()).containsExactly(new Condition(code, value)));
    }

    /**
     * 编号简称不能替代原话、实际规划条件和唯一的已确认物理列。
     */
    @Test
    void keepsIdentifierScopeUnresolvedWithoutCorroboration() {
        var quantity = new Field("measurements", "quantity");
        var code = new Field("measurements", "entity_code");
        var basis = identifierBasis(30, "库存商品编号", true);
        var plan = new Plan(
                "READY", null, "1", "SUM", "总量", null, List.of(quantity), List.of(new Condition(code, "XQ-018A")));
        var original = new RequestedTerm("商品 XQ-018A 的总量", "XQ-018A", "商品", "INCLUDE");
        var otherSource = identifierBasis(40, "商品编码", true);
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis, otherSource), plan, List.of(original), original.phrase(), null, null))
                .isNull();
        assertThat(QueryRequestedScope.resolve(
                        List.of(identifierBasis(30, "库存商品编号", false)),
                        plan,
                        List.of(original),
                        original.phrase(),
                        null,
                        null))
                .isNull();
        var substituted = new QuerySql().withTime(plan, List.of(new Condition(code, "XQ-019A")), null);
        assertThat(QueryRequestedScope.resolve(
                        List.of(basis), substituted, List.of(original), original.phrase(), null, null))
                .isNull();
    }

    /**
     * 原话指向名称、举例或排除时，完整编号不能被误当为本次必填条件。
     */
    @ParameterizedTest
    @CsvSource({"商品名称 XQ-018A 的总量,商品名称,INCLUDE", "查询商品总量，例如商品 XQ-018A,商品,INCLUDE", "排除商品 XQ-018A 后查询总量,商品,EXCLUDE"})
    void keepsIdentifierScopeUnresolvedForOtherPhrases(String phrase, String label, String mode) {
        var quantity = new Field("measurements", "quantity");
        var code = new Field("measurements", "entity_code");
        var basis = identifierBasis(30, "库存商品编号", true);
        var plan = new Plan(
                "READY", null, "1", "SUM", "总量", null, List.of(quantity), List.of(new Condition(code, "XQ-018A")));
        var term = new RequestedTerm(phrase, "XQ-018A", label, mode);

        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(term), phrase, null, null))
                .isNull();
    }

    /**
     * 以逻辑列名相同、物理身份可独立变化的候选验证指标已确认的筛选字段。
     */
    private Basis identifierBasis(long object, String identifierName, boolean required) {
        var code = new Field("measurements", "entity_code");
        var quantity = new Field("measurements", "quantity");
        String codeId = Long.toString(object + 1);
        String amountId = Long.toString(object + 2);
        var entry = new Entry(
                object,
                1,
                false,
                null,
                List.of(
                        new Column(object + 1, object + 1, code.column(), "varchar", false, "", 1),
                        new Column(object + 2, object + 2, quantity.column(), "int", false, "", 2)));
        var json = JsonMapper.builder().build();
        String objectId = Long.toString(object);
        var identity = new GovernanceTargetVO(objectId, "COLUMN", codeId);
        var identityFact = new GovernanceFactVO(
                identity,
                codeId,
                1,
                codeId,
                code.column(),
                json.createObjectNode().put("meaning", identifierName),
                List.of());
        var content = json.createObjectNode().put("rule", "SUM(measurements.quantity)");
        var rules = content.putObject("metricRules").put("dateMode", "NONE").put("unitMode", "NONE");
        rules.putArray("fixedFilters");
        var requiredIds = rules.putArray("requiredFilterFieldIds");
        if (required) {
            requiredIds.add(codeId);
        }
        var metric = new GovernanceFactVO(
                new GovernanceTargetVO(objectId, "METRIC", objectId),
                objectId,
                1,
                objectId,
                "总量",
                content,
                List.of(identity));
        return new Basis(
                null,
                null,
                0,
                "",
                Map.of(code.table(), new Table(entry, Map.of(code.column(), identifierName, quantity.column(), "数量"))),
                Map.of(codeId, code, amountId, quantity),
                Map.of("COLUMN:" + codeId, identityFact, "METRIC:" + objectId, metric),
                Map.of(code, identifierName, quantity, "数量"));
    }

    /**
     * 已发布编号与原话吻合时，补齐被模型截断的片段。
     */
    @Test
    void completesAGovernedNumberedValueWithoutMatchingLongerCodes() {
        var line = new Field("readings", "line_name");
        var basis = categoryBasis(line, 21L, "产线编号", "设备使用的产线编号");
        var mapping = ((ObjectNode) basis.fact("COLUMN", 21L).getContent()).putArray("valueMappings");
        mapping.addObject().put("code", "L12").put("meaning", "12号产线");
        mapping.addObject().put("code", "L21").put("meaning", "21号产线");
        var plan =
                new Plan("READY", null, "1", "VALUES", null, null, List.of(line), List.of(new Condition(line, "L12")));
        ValueComparison exact = (source, field, left, right) -> left.equals(right);
        var question = "2026年11月12号产线的产线净用电量合计是多少";
        var truncated = new RequestedTerm(question, "产线", null, "INCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(truncated), question, null, exact))
                .isNotNull()
                .satisfies(scope -> assertThat(scope.conditions()).containsExactly(new Condition(line, "L12")));

        // 理解与规划分别截出尾词和数字时，仍用同列唯一的发布编号恢复原值。
        var partialPlan = new QuerySql().withTime(plan, List.of(new Condition(line, "12")), null);
        assertThat(QueryRequestedScope.resolve(List.of(basis), partialPlan, List.of(truncated), question, null, exact))
                .isNotNull()
                .satisfies(scope -> assertThat(scope.conditions()).containsExactly(new Condition(line, "L12")));
        var missingFilter = new QuerySql().withTime(plan, List.of(), null);
        var fragment = new RequestedTerm(question, "12号", null, "INCLUDE");
        assertThat(QueryRequestedScope.resolve(List.of(basis), missingFilter, List.of(fragment), question, null, exact))
                .isNotNull()
                .satisfies(scope -> assertThat(scope.conditions()).containsExactly(new Condition(line, "L12")));

        // 模型单选不能引入更长编号的子串、示例或原话没给出的值，也不能丢弃其他编号。
        for (var other : List.of(
                "2026年11月112号产线的净用电量", "请查产线的净用电量",
                "查12号产线和21号产线的净用电量", "查产线的净用电量，例如12号产线")) {
            var unresolved = new RequestedTerm(other, "产线", null, "INCLUDE");
            assertThat(QueryRequestedScope.resolve(List.of(basis), plan, List.of(unresolved), other, null, exact))
                    .isNull();
        }
    }

    /**
     * 以不同物理列构造同一种业务词的治理映射。
     */
    private Basis categoryBasis(Field field, long id, String name, String meaning) {
        var basis = mock(Basis.class);
        var entry = new Entry(id, 1, false, null, List.of(new Column(id, id, field.column(), "varchar", false, "", 1)));
        var target = Long.toString(id);
        var content = JsonMapper.builder().build().createObjectNode();
        content.put("meaning", meaning);
        content.putArray("valueMappings").addObject().put("code", "ACCESSORIES").put("meaning", "配件");
        var column = new GovernanceFactVO(
                new GovernanceTargetVO(target, "COLUMN", target), target, 1, target, name, content, List.of());

        when(basis.tables()).thenReturn(Map.of(field.table(), new Table(entry, Map.of(field.column(), name))));
        when(basis.labels()).thenReturn(Map.of(field, name));
        when(basis.fact("COLUMN", id)).thenReturn(column);
        return basis;
    }

    /**
     * 使用正式字段映射形状提供明确物理身份和数据库原值。
     */
    private Basis orderStatus() {
        var basis = mock(Basis.class);
        var entry = new Entry(1, 1, false, null, List.of(new Column(15, 15, PAY.column(), "varchar", false, "", 1)));
        var column = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "15"),
                "15",
                1,
                "1",
                "支付状态",
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
                        {"valueMappings":[{"code":"PAID","meaning":"已支付"},{"code":"paid","meaning":"已支付"},
                          {"code":"UNPAID","meaning":"未支付"},{"code":"REFUNDED","meaning":"已退款"}]}
                        """),
                List.of());
        when(basis.tables()).thenReturn(Map.of("orders", new Table(entry, Map.of(PAY.column(), "支付状态"))));
        when(basis.labels()).thenReturn(Map.of(PAY, "支付状态"));
        when(basis.fact("COLUMN", 15)).thenReturn(column);
        return basis;
    }
}
