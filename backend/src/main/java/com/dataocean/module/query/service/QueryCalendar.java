package com.dataocean.module.query.service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;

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
 */
record QueryCalendar(
        LocalDate anchor,
        Kind kind,
        LocalDate start,
        LocalDate end,
        boolean daily,
        boolean total,
        boolean needsMonth,
        boolean restated) {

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
     * 时钟只来自已冻结的本人请求，补充和接管不重置当前日。
     *
     * @param anchor 原始接受时刻
     * @param question 用户原问
     * @param supplement 本轮实际补充
     * @param qualifier 已核验的度量限定
     */
    record Input(String anchor, String question, String supplement, String qualifier) {}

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

    /**
     * 未指定单日时不可用区间起点替代。
     */
    LocalDate day() {
        return kind == Kind.DAY ? start : null;
    }

    /**
     * 两个比较月份不等于连续日期范围。
     */
    QueryDates.DayRange range() {
        return kind == Kind.RANGE ? new QueryDates.DayRange(start, end) : null;
    }

    /**
     * 已确认的自然月。
     */
    YearMonth month() {
        return kind == Kind.MONTH ? YearMonth.from(start) : null;
    }

    /**
     * 比较次序与回执保持一致。
     */
    QueryMonthComparison comparison() {
        return kind == Kind.COMPARE ? new QueryMonthComparison(YearMonth.from(start), YearMonth.from(end)) : null;
    }
}
