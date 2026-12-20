package com.dataocean.module.query.service;

import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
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
     * 只发送最近一轮必要的历史摘要。
     */
    record Prior(String requestId, String question, String metric, TimeSelection time, boolean filtered) {
        /**
         * 旧请求缺少筛选时不能请求替换。
         */
        static Prior from(MemoryTurn turn) {
            if (turn == null) {
                return null;
            }
            var plan = turn.plan();
            return new Prior(
                    turn.requestId(),
                    turn.question(),
                    plan.metric(),
                    plan.time(),
                    plan.filters() != null && !plan.filters().isEmpty());
        }
    }

    /**
     * 带回指前缀的补充解析只能引用刚刚理解过的原问。
     */
    record Input(
            String question,
            String supplement,
            String reply,
            QueryCalendar calendar,
            Prior prior,
            String referenceClause) {}

    /**
     * 历史筛选只提交身份序号、当前允许的名称和方向。
     */
    record Field(int index, List<String> names, boolean excluded) {}

    /**
     * 一次回指对应原问中的一个维度。
     */
    record Reference(String dimension, List<Field> fields) {}

    /**
     * 无唯一选择时保持空值。
     */
    record Choice(Integer index) {}

    /**
     * 不信任回包中的轮次标识、时间跨度或用户取值。
     */
    QueryHistory verify(Input input) {
        var prior = input.prior();
        boolean range = kind == Kind.WEEK || kind == Kind.MONTH;
        if (kind == null
                || !Objects.equals(previousId, prior == null ? null : prior.requestId())
                || search == null
                || search.isBlank()
                || search.length() > 2000
                || range != (start != null)
                || range != (end != null)
                || kind == Kind.MONTH
                        && (prior == null
                                || prior.time() == null
                                || start.getDayOfMonth() != 1
                                || !YearMonth.from(start).atEndOfMonth().equals(end))
                || kind == Kind.WEEK
                        && (start.getDayOfWeek().getValue() != 1
                                || !start.plusDays(6).equals(end)
                                || !end.isBefore(input.calendar().anchor())
                                || end.plusDays(7).isBefore(input.calendar().anchor()))
                || offset != null && (offset != 1 && offset != -1 || kind != Kind.ADJACENT && kind != Kind.CHANGE_DATE)
                || kind == Kind.ADJACENT && offset == null
                || shortValue != null
                        && (kind != Kind.NEW
                                || prior == null
                                || !prior.filtered()
                                || input.supplement() != null
                                || shortValue.isBlank()
                                || !input.question().contains(shortValue))) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return this;
    }

    /**
     * 仅明确按月承接时应用完整月份。
     */
    YearMonth month() {
        return kind == Kind.MONTH ? YearMonth.from(start) : null;
    }
}
