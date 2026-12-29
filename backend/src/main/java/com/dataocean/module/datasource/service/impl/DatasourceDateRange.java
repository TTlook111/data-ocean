package com.dataocean.module.datasource.service.impl;

import com.dataocean.common.exception.BizIllegalException;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 采集和结构核实列表将用户选择的自然日转换为平台 UTC 半开区间。
 *
 * @param from 起始日零时，空表示无下界
 * @param until 结束日的次日零时，空表示无上界
 */
record DatasourceDateRange(LocalDateTime from, LocalDateTime until) {
    /**
     * 两端独立取当地日期起点，避免夏令时变化造成多查或漏查。
     */
    static DatasourceDateRange parse(String first, String last, String timeZone) {
        try {
            var zone = ZoneId.of(timeZone == null ? "Asia/Shanghai" : timeZone);
            var from = first == null
                    ? null
                    : LocalDate.parse(first)
                            .atStartOfDay(zone)
                            .withZoneSameInstant(ZoneOffset.UTC)
                            .toLocalDateTime();
            var until = last == null
                    ? null
                    : LocalDate.parse(last)
                            .plusDays(1)
                            .atStartOfDay(zone)
                            .withZoneSameInstant(ZoneOffset.UTC)
                            .toLocalDateTime();
            if (from != null && until != null && !until.isAfter(from)) {
                throw BizIllegalException.invalid("开始日期不得晚于结束日期");
            }
            return new DatasourceDateRange(from, until);
        } catch (DateTimeException invalid) {
            throw BizIllegalException.invalid("日期或时区不正确");
        }
    }
}
