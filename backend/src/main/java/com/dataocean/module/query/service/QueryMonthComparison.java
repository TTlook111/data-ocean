package com.dataocean.module.query.service;

import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/**
 * 两个完整自然月，基期与对比期影响答案顺序和涨跌方向。
 */
record QueryMonthComparison(YearMonth base, YearMonth target) {

    /**
     * 日期比较由服务端确认，模型只提供指标及业务字段。
     */
    static final String MODE = "MONTH_COMPARE";

    /**
     * JDBC 和交付核对使用的受控月份结果列。
     */
    static final String COLUMN = "comparison_month";

    /**
     * 比较模式以起始值记录基期的月初，结束值记录对比期的月末。
     */
    TimeSelection bind(Field field) {
        return new TimeSelection(
                field, MODE, base.atDay(1).toString(), target.atEndOfMonth().toString(), false);
    }

    /**
     * 无论基期是否更早，关联核对始终从真实最早日开始。
     */
    LocalDate firstDay() {
        return (base.isBefore(target) ? base : target).atDay(1);
    }

    /**
     * 实际涉及月份的最晚日，交给现有适用窗口检查。
     */
    LocalDate lastDay() {
        return (base.isAfter(target) ? base : target).atEndOfMonth();
    }

    /**
     * 只还原已确定且合法的两个自然月。
     */
    static QueryMonthComparison from(TimeSelection time) {
        if (time == null || !MODE.equals(time.mode())) {
            return null;
        }
        if (time.start() == null || time.end() == null || Boolean.TRUE.equals(time.defaulted())) {
            throw QueryFailure.knowledge();
        }
        try {
            var start = LocalDate.parse(time.start());
            var end = LocalDate.parse(time.end());
            var base = YearMonth.from(start);
            var target = YearMonth.from(end);
            if (!start.equals(base.atDay(1)) || !end.equals(target.atEndOfMonth()) || base.equals(target)) {
                // 区间不是完整月份或指向同一月时，不派发比较。
                throw QueryFailure.knowledge();
            }
            return new QueryMonthComparison(base, target);
        } catch (DateTimeException invalid) {
            throw QueryFailure.invalidParameter();
        }
    }

    /**
     * 回读只接受 SQL 选定的两个月份，缺记录保留空值并以基期为首行。
     */
    void orderRows(QueryDataVO data) {
        if (data.isTruncated()) {
            throw QueryFailure.technical();
        }
        var actual = new HashMap<String, String>();
        for (var row : data.getRows()) {
            // 分组后一个月只允许一行，拒绝实际窗口之外的标签。
            if (row.size() != 2
                    || !base.toString().equals(row.get(0)) && !target.toString().equals(row.get(0))
                    || actual.containsKey(row.get(0))) {
                throw QueryFailure.technical();
            }
            actual.put(row.get(0), row.get(1));
        }
        data.setRows(List.of(
                Arrays.asList(base.toString(), actual.get(base.toString())),
                Arrays.asList(target.toString(), actual.get(target.toString()))));
    }

    /**
     * 只从实际月值计算差额和涨跌幅，基期为零时不返回虚构百分比。
     */
    String summarize(QueryDataVO data) {
        if (data.isTruncated()
                || data.getRows().size() != 2
                || data.getColumns().size() != 2
                || !COLUMN.equals(data.getColumns().get(0).getName())) {
            return null;
        }
        var before = data.getRows().get(0);
        var after = data.getRows().get(1);
        if (before.size() != 2
                || after.size() != 2
                || !base.toString().equals(before.get(0))
                || !target.toString().equals(after.get(0))) {
            return null;
        }
        var label = data.getColumns().get(1).getLabel();
        var unit = data.getUnit() == null || data.getUnit().isBlank() ? "" : " " + data.getUnit();
        var amounts = base + " 的" + label + "为 " + amount(before.get(1), unit) + "，" + target + " 为 "
                + amount(after.get(1), unit) + "。";
        if (before.get(1) == null || after.get(1) == null) {
            return amounts + "有月份缺少数据，无法计算差额和涨跌幅。";
        }
        try {
            var baseline = new BigDecimal(before.get(1));
            var difference = new BigDecimal(after.get(1)).subtract(baseline);
            var detail = "以 " + base + " 为基准，" + target
                    + (difference.signum() < 0 ? " 减少 " : difference.signum() > 0 ? " 增加 " : " 持平，差额为 ")
                    + difference.abs().toPlainString() + unit + "。";
            if (baseline.signum() == 0) {
                return amounts + detail + "基准月为零，涨跌幅无法计算。";
            }
            var percent = difference.movePointRight(2).divide(baseline, 4, RoundingMode.HALF_UP);
            var rate = baseline.signum() < 0 ? "按负数基期原值计算的涨跌幅为 " : "涨跌幅为 ";
            return amounts + detail + rate + (percent.signum() > 0 ? "+" : "") + percent.toPlainString() + "%。";
        } catch (NumberFormatException invalid) {
            return amounts + "结果无法按数值计算差额和涨跌幅。";
        }
    }

    /**
     * 缺测与实测零值分开显示。
     */
    private String amount(String value, String unit) {
        return value == null ? "暂无数据" : value + unit;
    }
}
