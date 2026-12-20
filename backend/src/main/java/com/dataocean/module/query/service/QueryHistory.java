package com.dataocean.module.query.service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Python 指定的上文承接方式。物理表、字段和筛选值只能由原始执行血缘提供。
 *
 * @param previousId 上一已授权轮次
 * @param kind 时间或条件变更
 * @param start 月或自然周起点
 * @param end 月或自然周终点
 * @param offset 相对原日期的天数
 * @param shortValue 本轮用户明确填写的候选值
 * @param continuation 是否可以核验历史条件
 * @param search 受限的召回输入
 */
record QueryHistory(
        String previousId,
        Kind kind,
        LocalDate start,
        LocalDate end,
        Integer offset,
        String shortValue,
        boolean continuation,
        String search) {
    /**
     * 仅封闭类型可影响执行计划。
     */
    enum Kind {
        NEW,
        ASK_MONTH,
        MONTH,
        ADJACENT,
        WEEK,
        KEEP_DATE,
        KEEP_SCOPE,
        CHANGE_DATE
    }

    /**
     * 不信任回包中的轮次标识、时间跨度或用户取值。
     */
    QueryHistory verify(String priorId, QueryCalendar calendar) {
        boolean range = kind == Kind.WEEK || kind == Kind.MONTH;
        if (kind == null
                || !Objects.equals(previousId, priorId)
                || search == null
                || search.isBlank()
                || search.length() > 2000
                || range != (start != null)
                || range != (end != null)
                || kind == Kind.MONTH
                        && (priorId == null
                                || start.getDayOfMonth() != 1
                                || !YearMonth.from(start).atEndOfMonth().equals(end))
                || kind == Kind.WEEK
                        && (start.getDayOfWeek().getValue() != 1
                                || ChronoUnit.DAYS.between(start, end) != 6
                                || !end.isBefore(calendar.anchor())
                                || ChronoUnit.DAYS.between(end, calendar.anchor()) > 7)
                || offset != null && (offset != 1 && offset != -1 || kind != Kind.ADJACENT && kind != Kind.CHANGE_DATE)
                || kind == Kind.ADJACENT && offset == null
                || shortValue != null
                        && (kind != Kind.NEW || priorId == null || shortValue.isBlank() || shortValue.length() > 120)) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return this;
    }
}
