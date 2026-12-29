package com.dataocean.module.datasource.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataocean.common.exception.BizIllegalException;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 采集与结构变化按浏览器时区筛选，同时避免非法日期引发服务器错误。
 */
class DatasourceDateRangeTest {

    /**
     * 非法日期、无效时区和倒置范围属于请求错误。
     */
    @ParameterizedTest
    @CsvSource({"2026-02-31,2026-03-01,UTC", "2026-12-02,2026-12-01,UTC", "2026-12-01,2026-12-02,Invalid/Zone"})
    void rejectsInvalidInput(String from, String to, String zone) {
        assertThatThrownBy(() -> DatasourceDateRange.parse(from, to, zone))
                .isInstanceOfSatisfying(BizIllegalException.class, error -> assertThat(error.getStatus())
                        .isEqualTo(400));
    }

    /**
     * 夏令时回拨日保留完整的 25 小时，单边时间不擅自补充另一端。
     */
    @Test
    void usesLocalMidnightBeforeConvertingBounds() {
        var range = DatasourceDateRange.parse("2026-11-01", "2026-11-01", "America/New_York");
        assertThat(range.from()).isEqualTo(LocalDateTime.of(2026, 11, 1, 4, 0));
        assertThat(range.until()).isEqualTo(LocalDateTime.of(2026, 11, 2, 5, 0));
        var partial = DatasourceDateRange.parse(null, "2026-12-31", "Asia/Shanghai");
        assertThat(partial.from()).isNull();
        assertThat(partial.until()).isEqualTo(LocalDateTime.of(2026, 12, 31, 16, 0));
    }
}
