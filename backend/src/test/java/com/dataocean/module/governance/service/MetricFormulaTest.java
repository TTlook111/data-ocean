package com.dataocean.module.governance.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataocean.module.governance.entity.dto.MetricFilterDTO;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 公式只提取受控运算及有序的依赖列，不把输入当作可执行 SQL。
 */
class MetricFormulaTest {

    /**
     * 不同行业共用运算类型，分子、分母与计算输入顺序固定。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "SUM(line.price * line.units)|SUM_PRODUCT|line.price|line.units",
                "sum ( grid.power * grid.hours )|SUM_PRODUCT|grid.power|grid.hours",
                "SUM(s.events.cost) / COUNT(DISTINCT s.events.reference)|SUM_PER_DISTINCT|s.events.cost|s.events.reference",
                "SUM(parts.quantity)/COUNT(DISTINCT jobs.id)|SUM_PER_DISTINCT|parts.quantity|jobs.id",
                "SUM(meters.consumption)/SUM(meters.output)|SUM_RATIO|meters.consumption|meters.output",
                "SUM(grid.supplied - grid.returned)|SUM_DIFFERENCE|grid.supplied|grid.returned"
            })
    void preservesOperands(String expression, String op, String left, String right) {
        var formula = MetricFormula.parse(expression);
        assertThat(formula).isNotNull();
        assertThat(formula.operation()).isEqualTo(op);
        assertThat(formula.fields()).containsExactly(left, right);
    }

    /**
     * 条件计数的去重键必须相同，状态列与计数键都是治理依赖。
     */
    @Test
    void separatesSubsetFromPopulation() {
        var formula = MetricFormula.parse(
                "COUNT(DISTINCT CASE WHEN jobs.state = 'VOID' THEN jobs.id END) / COUNT(DISTINCT jobs.id)");
        assertThat(formula).isNotNull();
        assertThat(formula.operation()).isEqualTo("COUNT_SHARE");
        assertThat(formula.fields()).isEqualTo(List.of("jobs.id", "jobs.state"));
        assertThat(formula.subsetValue()).isEqualTo("VOID");
    }

    /**
     * 数值条件须能按目录类型绑定，且分子列不能以必要条件或固定条件重新限制分母。
     */
    @Test
    void requiresAnIndependentTypedSubset() {
        var types = Map.of("1", "varchar", "2", "integer", "3", "text");
        var ids = List.of("1", "2");
        var rules = new MetricRulesDTO("NONE", null, List.of(), "FIXED", "%", null);
        var rule = "COUNT(DISTINCT CASE WHEN tasks.flag='1' THEN tasks.code END)/COUNT(DISTINCT tasks.code)";
        var formula = MetricFormula.parse(rule);
        assertThat(MetricRules.validOperands(formula, rules, ids, types::get)).isTrue();
        assertThat(MetricRules.validOperands(formula, rules, List.of("1", "1"), types::get))
                .isFalse();
        assertThat(MetricRules.validOperands(
                        MetricFormula.parse(rule.replace("'1'", "'VOID'")), rules, ids, types::get))
                .isFalse();
        // 其他维度可以共同限定总体。
        rules.setRequiredFilterFieldIds(List.of("3"));
        assertThat(MetricRules.validOperands(formula, rules, ids, types::get)).isTrue();
        rules.setRequiredFilterFieldIds(List.of("2"));
        assertThat(MetricRules.validOperands(formula, rules, ids, types::get)).isFalse();
        rules.setRequiredFilterFieldIds(List.of());
        rules.setFixedFilters(List.of(new MetricFilterDTO("2", "0")));
        assertThat(MetricRules.validOperands(formula, rules, ids, types::get)).isFalse();
        rules.setFixedFilters(List.of(new MetricFilterDTO("3", "B")));
        assertThat(MetricRules.validOperands(formula, rules, ids, types::get)).isTrue();
        rules.setUnit("次");
        assertThat(MetricRules.validOperands(formula, rules, ids, types::get)).isFalse();
    }

    /**
     * 运算字段不完整、缺失单位或数值列类型变更时不能执行复合指标。独立去重仍允许文本键。
     */
    @Test
    void rejectsIncompleteOrUnconfirmedOperands() {
        var types = Map.of("1", "varchar", "2", "numeric");
        var rules = new MetricRulesDTO("NONE", null, List.of(), "NONE", null, null);
        var count = MetricFormula.parse("COUNT(DISTINCT tasks.code)");
        assertThat(MetricRules.validOperands(count, rules, List.of("1"), types::get))
                .isTrue();
        var formula = MetricFormula.parse("SUM(tasks.hours)/COUNT(DISTINCT tasks.code)");
        assertThat(MetricRules.validOperands(formula, rules, List.of("2", "1"), types::get))
                .isFalse();
        rules.setUnitMode("FIXED");
        rules.setUnit("小时/项");
        assertThat(MetricRules.validOperands(formula, rules, List.of("2"), types::get))
                .isFalse();
        assertThat(MetricRules.validOperands(formula, rules, List.of("1", "2"), types::get))
                .isFalse();
        assertThat(MetricRules.validOperands(formula, rules, List.of("2", "1"), types::get))
                .isTrue();
        var unknown = new MetricFormula("AVG", List.of("tasks.hours"), null);
        assertThat(MetricRules.validOperands(unknown, rules, List.of("2"), types::get))
                .isFalse();
    }

    /**
     * 不能把任意函数、嵌套表达式、不同分母或带额外条件的片段写成已确认计算。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "COUNT(DISTINCT CASE WHEN a.state=' ' THEN a.id END)/COUNT(DISTINCT a.id)",
                "SUM(amount)",
                "SUM(a.x*b.y*z.w)",
                "SUM(a.x) / 0",
                "SUM(a.x) / AVG(a.y)",
                "SUM(a.x * a.y); DELETE FROM a",
                "SUM(a.x) / COUNT(a.id)",
                "SUM(a.x) / SUM(SUM(a.y))",
                "COUNT(DISTINCT CASE WHEN a.state='X' THEN a.id END)/COUNT(DISTINCT b.id)",
                "COUNT(DISTINCT CASE WHEN a.state='X' OR 1=1 THEN a.id END)/COUNT(DISTINCT a.id)",
                "COUNT(DISTINCT CASE WHEN a.state='X' THEN a.id END)/COUNT(DISTINCT a.id) WHERE 1=1"
            })
    void rejectsExpressionsOutsideGrammar(String expression) {
        assertThat(MetricFormula.parse(expression)).isNull();
    }
}
