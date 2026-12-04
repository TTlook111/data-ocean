package com.dataocean.module.knowledge.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO;

import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 在审核时验证固定窗口和独立期望，在运行时对账同一组日期、状态、精确数值及单位。
 */
public final class KnowledgeMetricComparison {

    /**
     * 题单按十进制原文保存人工预期，避免浏览器浮点舍入。
     */
    private static final Pattern DECIMAL = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)");

    /**
     * 纯比较规则没有实例状态。
     */
    private KnowledgeMetricComparison() {
        // 禁止实例化。
    }

    /**
     * 草稿允许缺项，审核及后台执行前要求窗口中的每一天都有明确判定。
     */
    public static void requireExpected(KnowledgeMetricRuleDTO rule, KnowledgeMetricValuesDTO expected) {
        if (rule == null
                || rule.getMetricId() == null
                || rule.getMetricId().isBlank()
                || rule.getFromDate() == null
                || rule.getToDate() == null
                || rule.getFromDate().getYear() < 1
                || rule.getToDate().getYear() > 9999) {
            throw BizIllegalException.invalid("请选择指标和固定业务日期");
        }
        long days = ChronoUnit.DAYS.between(rule.getFromDate(), rule.getToDate()) + 1;
        if (days < 1
                || days > 366
                || expected == null
                || expected.getUnit() == null
                || expected.getPoints() == null
                || expected.getPoints().size() != days) {
            throw BizIllegalException.invalid("请为固定窗口中的每一天填写独立期望，并确认单位");
        }
        var fields = new HashSet<String>();
        if (rule.getFilters() != null
                && rule.getFilters().stream()
                        .anyMatch(filter -> filter == null
                                || filter.getFieldId() == null
                                || filter.getFieldId().isBlank()
                                || filter.getValue() == null
                                || filter.getValue().isBlank()
                                || !fields.add(filter.getFieldId()))) {
            throw BizIllegalException.invalid("请补齐筛选字段和值，每个字段只能指定一次");
        }
        for (int i = 0; i < days; i++) {
            // 与日期逐个配对，单值聚合始终返回一行，SQL 空值独立表达。
            var point = expected.getPoints().get(i);
            if (point == null
                    || !rule.getFromDate().plusDays(i).equals(point.getDate())
                    || point.getState() == null
                    || !switch (point.getState()) {
                        case "VALUE" -> point.getValue() != null
                                && DECIMAL.matcher(point.getValue()).matches();
                        case "NULL" -> point.getValue() == null;
                        case "MISSING" -> days > 1 && point.getValue() == null;
                        default -> false;
                    }) {
                throw BizIllegalException.invalid("请按业务日逐项确认数值、空值或无记录");
            }
        }
    }

    /**
     * 数值按十进制数学值精确比较，单位和日期逐项完全相等。
     */
    public static boolean matches(KnowledgeMetricValuesDTO expected, KnowledgeMetricValuesDTO actual) {
        if (!Objects.equals(expected.getUnit(), actual.getUnit())
                || expected.getPoints().size() != actual.getPoints().size()) {
            return false;
        }
        for (int i = 0; i < expected.getPoints().size(); i++) {
            // 零、空值与未返回的日期均有独立业务含义。
            var left = expected.getPoints().get(i);
            var right = actual.getPoints().get(i);
            if (!left.getDate().equals(right.getDate())
                    || !left.getState().equals(right.getState())
                    || "VALUE".equals(left.getState())
                            && new BigDecimal(left.getValue()).compareTo(new BigDecimal(right.getValue())) != 0) {
                return false;
            }
        }
        return true;
    }
}
