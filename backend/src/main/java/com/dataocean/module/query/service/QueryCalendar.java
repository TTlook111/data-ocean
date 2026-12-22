package com.dataocean.module.query.service;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Python 根据冻结原话解析的日期证据。Java 只检查日历、时钟、边界及实际绑定列。
 *
 * @param anchor 接受日
 * @param kind 时间范围类型
 * @param start 闭区间起点或基准月首日
 * @param end 闭区间终点或对照月首日
 * @param daily 明确按日展开
 * @param total 明确期间汇总
 * @param needsMonth 需要补充月份
 * @param restated 已在补充中完整重述原月份
 * @param timeIntent Python 提供的完整时间片段及交付关系，旧回执可为空
 */
record QueryCalendar(
        LocalDate anchor,
        Kind kind,
        LocalDate start,
        LocalDate end,
        boolean daily,
        boolean total,
        boolean needsMonth,
        boolean restated,
        @JsonInclude(JsonInclude.Include.NON_NULL) TimeIntent timeIntent) {

    /**
     * 时间原词仅作为 Python 决定的证据，平台只检查结构及回执的一致性。
     *
     * @param windows 相互独立的时间片段
     * @param output 交付关系
     */
    record TimeIntent(List<String> windows, TimeOutput output) {}

    /**
     * Python 时间意图的封闭交付关系。
     */
    enum TimeOutput {
        SINGLE,
        SEPARATE,
        COMBINED,
        MONTH_COMPARE,
        UNCONFIRMED
    }

    /**
     * 模型只在无法由日历唯一确定的表达上提供候选日期，仍须独立复核。
     */
    enum Kind {
        NONE,
        MODEL,
        DAY,
        RANGE,
        MONTH,
        COMPARE,
        INVALID
    }

    /**
     * 仅在受支持范围内接受跨端回执，禁止非法日期降级为默认值。
     */
    QueryCalendar verify(LocalDate expected) {
        if (kind == Kind.INVALID) {
            throw QueryFailure.invalidParameter();
        }
        if (kind == null
                || !expected.equals(anchor)
                || (start == null) != (end == null)
                || (start == null) != (kind == Kind.NONE || kind == Kind.MODEL)) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        if (timeIntent != null) {
            // 证据仅作结构和长度校验，窗口数及交付关系的业务判断由 Python 完成。
            var windows = timeIntent.windows();
            var output = timeIntent.output();
            if (windows == null
                    || windows.isEmpty()
                    || windows.stream().anyMatch(window -> window == null || window.isBlank())
                    || windows.stream().mapToInt(String::length).sum() > 1200
                    || output == null) {
                throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
            }
        }
        if (start != null) {
            if (kind == Kind.DAY && !start.equals(end)
                    || kind == Kind.MONTH
                            && (start.getDayOfMonth() != 1
                                    || !YearMonth.from(start).atEndOfMonth().equals(end))
                    || kind == Kind.COMPARE
                            && (start.equals(end) || start.getDayOfMonth() != 1 || end.getDayOfMonth() != 1)
                    || kind == Kind.RANGE && end.isBefore(start)) {
                throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
            }
            if (kind == Kind.RANGE && ChronoUnit.DAYS.between(start, end) > 365) {
                throw QueryFailure.resource();
            }
        }
        return this;
    }
}
