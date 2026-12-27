package com.dataocean.module.governance.service;

import com.dataocean.module.governance.entity.dto.RelationWindowDTO;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;

/**
 * 治理、知识和 JDBC 共用结构化日期窗口检查。
 */
public final class RelationWindows {

    /**
     * 历史无适用条件的关联沿用不限日期。
     */
    private static final Window UNRESTRICTED = new Window(null, null);

    /**
     * 日期窗口只接受无歧义的四位年及两位月日。
     */
    private static final Pattern ISO_DAY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /**
     * 确认后的含端点业务日期范围。
     *
     * @param validFrom 最早适用日，空值表示开放起点
     * @param validThrough 最晚适用日，空值表示开放终点
     */
    public record Window(LocalDate validFrom, LocalDate validThrough) {

        /**
         * 两端均开放时，执行方无需提供业务日期。
         */
        public boolean unrestricted() {
            return validFrom == null && validThrough == null;
        }
    }

    /**
     * 静态规则不维护可变状态。
     */
    private RelationWindows() {}

    /**
     * 仅校验已经结构化的日期端点是否有效。
     */
    public static Window bounds(RelationWindowDTO input) {
        return input == null ? UNRESTRICTED : confirmed(input.getMode(), input.getValidFrom(), input.getValidThrough());
    }

    /**
     * 执行端不解释文字条件。
     */
    public static Window bounds(JsonNode content) {
        var input = content.path("relationWindow");
        return input.isMissingNode() || input.isNull() ? UNRESTRICTED : confirmed(input);
    }

    /**
     * 向语义复核提供保存的日期端点，供复核区分结构化日期与仍需处理的正文。
     */
    public static Window confirmed(JsonNode input) {
        return input.isObject()
                ? confirmed(
                        input.path("mode").asString(null),
                        input.path("validFrom").asString(null),
                        input.path("validThrough").asString(null))
                : null;
    }

    /**
     * 统一治理写入和问数读取语义。空值保留为开放端点。
     */
    private static Window confirmed(String mode, String from, String through) {
        if ("NONE".equals(mode) && from == null && through == null) {
            // 由业务确认人明确作出无限制的选择。
            return UNRESTRICTED;
        }
        if (!"DATE_RANGE".equals(mode)
                || from == null && through == null
                || from != null && !ISO_DAY.matcher(from).matches()
                || through != null && !ISO_DAY.matcher(through).matches()) {
            // 部分填写和非日期格式无法形成有效的运行窗口。
            return null;
        }
        try {
            // 日历解析同时验证闰年和月份日期。
            var start = from == null ? null : LocalDate.parse(from);
            var end = through == null ? null : LocalDate.parse(through);
            return start != null && end != null && end.isBefore(start) ? null : new Window(start, end);
        } catch (DateTimeParseException invalid) {
            // 格式正确但不在实际日历中的日期不能发布。
            return null;
        }
    }
}
