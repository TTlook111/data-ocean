package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * History 的协议与执行边界。
 */
class QueryHistoryTest {

    /**
     * 冻结在闰年二月之后的周一，跨月边界和历史窗口使用同一锚点。
     */
    private static final LocalDate ANCHOR = LocalDate.of(2024, 3, 4);

    /**
     * 每种窗口只允许协议规定的起止形状，比较窗口可按用户指定的反向顺序传入。
     */
    @ParameterizedTest
    @CsvSource({
        "NONE,,,true",
        "MODEL,,,true",
        "DAY,0,0,true",
        "MONTH,-32,-4,true",
        "RANGE,-365,0,true",
        "COMPARE,-3,-32,true",
        "COMPARE,-32,-3,true",
        ",,,false",
        "MODEL,0,1,false",
        "NONE,0,0,false",
        "DAY,,,false",
        "DAY,0,,false",
        "DAY,,0,false",
        "DAY,0,1,false",
        "MONTH,-31,-4,false",
        "MONTH,-32,-5,false",
        "RANGE,1,0,false",
        "COMPARE,-3,-3,false",
        "COMPARE,-2,-32,false",
        "COMPARE,-32,-2,false"
    })
    void validatesCalendarEnvelopes(QueryCalendar.Kind kind, Integer start, Integer end, boolean valid) {
        var input = new QueryCalendar(ANCHOR, kind, day(start), day(end), false, false, false, false, null);
        if (valid) {
            assertThat(input.verify(ANCHOR)).isSameAs(input);
        } else {
            assertThatThrownBy(() -> input.verify(ANCHOR))
                    .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.diagnostic())
                            .isEqualTo("QUERY_PROTOCOL_INVALID"));
        }
    }

    /**
     * 无效用户日期和超资源窗口需要不同的错误类别，均不能继续执行。
     */
    @Test
    void separatesInvalidParametersFromResourceLimits() {
        var invalid =
                new QueryCalendar(ANCHOR, QueryCalendar.Kind.INVALID, null, null, false, false, false, false, null);
        var excessive = new QueryCalendar(
                ANCHOR, QueryCalendar.Kind.RANGE, day(-366), ANCHOR, false, false, false, false, null);
        assertThatThrownBy(() -> invalid.verify(ANCHOR))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.parameterMismatch())
                        .isTrue());
        assertThatThrownBy(() -> excessive.verify(ANCHOR)).hasMessage("RESOURCE_EXCEEDED");
    }

    /**
     * 平台只核对时间证据的协议结构，窗口关系及完整性由 Python 核验。
     */
    @Test
    void validatesTimeEvidenceStructure() {
        var windows = List.of("2024年2月12日至15日", "2024年3月");
        var unconfirmed = new QueryCalendar.TimeIntent(windows, QueryCalendar.TimeOutput.UNCONFIRMED);
        var partial = new QueryCalendar(
                ANCHOR, QueryCalendar.Kind.RANGE, day(-21), day(-18), false, false, false, false, unconfirmed);
        assertThat(partial.verify(ANCHOR)).isSameAs(partial);

        var missing = new QueryCalendar.TimeIntent(List.of(), QueryCalendar.TimeOutput.UNCONFIRMED);
        var blank = new QueryCalendar.TimeIntent(List.of(" "), QueryCalendar.TimeOutput.UNCONFIRMED);
        var unknown = new QueryCalendar.TimeIntent(windows, null);
        for (var invalid : List.of(missing, blank, unknown)) {
            // 证据集合及枚举仍须符合协议，不能接受空字段。
            var envelope = new QueryCalendar(
                    ANCHOR, QueryCalendar.Kind.MODEL, null, null, false, false, false, false, invalid);
            assertThatThrownBy(() -> envelope.verify(ANCHOR)).isInstanceOf(QueryFailure.class);
        }

        var waiting = new QueryCalendar(
                ANCHOR, QueryCalendar.Kind.MODEL, null, null, false, false, false, false, unconfirmed);
        assertThat(waiting.verify(ANCHOR)).isSameAs(waiting);
    }

    /**
     * 旧窗口不能越过实际授权的前轮，周和月只接受确定的完整区间。
     */
    @ParameterizedTest
    @CsvSource({
        "WEEK,-7,-1,,true", "MONTH,-32,-4,,true", "ADJACENT,,,1,true", "ADJACENT,,,-1,true",
        "CHANGE_DATE,,,-1,true", "KEEP_SCOPE,,,,true", ",,,,false", "MONTH,-32,,,false",
        "MONTH,,-4,,false", "WEEK,-6,-1,,false", "WEEK,-7,-2,,false", "WEEK,0,6,,false",
        "WEEK,-14,-8,,false", "MONTH,-31,-4,,false", "MONTH,-32,-5,,false", "NEW,0,0,,false",
        "ADJACENT,,,,false", "ADJACENT,,,0,false", "ADJACENT,,,2,false", "NEW,,,1,false"
    })
    void validatesHistoryEnvelopes(QueryHistory.Kind kind, Integer start, Integer end, Integer offset, boolean valid) {
        var input = new QueryHistory("prior", kind, day(start), day(end), offset, null, true, "摘要");
        var calendar = new QueryCalendar(ANCHOR, QueryCalendar.Kind.NONE, null, null, false, false, false, false, null);
        if (valid) {
            assertThat(input.verify("prior", calendar)).isSameAs(input);
        } else {
            assertThatThrownBy(() -> input.verify("prior", calendar)).isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 拒绝跨会话引用和越界补充值，极端日期也只能得到受控协议错误。
     */
    @Test
    void refusesUnboundOrOversizedHistory() {
        var calendar = new QueryCalendar(ANCHOR, QueryCalendar.Kind.NONE, null, null, false, false, false, false, null);
        var accepted = new QueryHistory(
                "prior", QueryHistory.Kind.NEW, null, null, null, "甲".repeat(120), false, "查".repeat(2000));
        assertThat(accepted.verify("prior", calendar)).isSameAs(accepted);
        assertThatThrownBy(() -> accepted.verify("other", calendar)).isInstanceOf(QueryFailure.class);
        for (var invalid : List.of(
                new QueryHistory(null, QueryHistory.Kind.MONTH, day(-32), day(-4), null, null, true, "查"),
                new QueryHistory(null, QueryHistory.Kind.NEW, null, null, null, "甲", true, "查"),
                new QueryHistory("prior", QueryHistory.Kind.KEEP_SCOPE, null, null, null, "甲", true, "查"),
                new QueryHistory("prior", QueryHistory.Kind.NEW, null, null, null, " ", true, "查"),
                new QueryHistory("prior", QueryHistory.Kind.NEW, null, null, null, "甲".repeat(121), true, "查"),
                new QueryHistory("prior", QueryHistory.Kind.NEW, null, null, null, null, true, null),
                new QueryHistory("prior", QueryHistory.Kind.NEW, null, null, null, null, true, " "),
                new QueryHistory("prior", QueryHistory.Kind.NEW, null, null, null, null, true, "查".repeat(2001)),
                new QueryHistory(
                        "prior",
                        QueryHistory.Kind.WEEK,
                        LocalDate.MAX.minusDays(4),
                        LocalDate.MAX,
                        null,
                        null,
                        true,
                        "查"))) {
            // 所有不满足约束的回包在相同边界结束。
            assertThatThrownBy(() -> invalid.verify(invalid.previousId(), calendar))
                    .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.diagnostic())
                            .isEqualTo("QUERY_PROTOCOL_INVALID"));
        }
    }

    /**
     * 缺失日期保持为空，避免把协议缺项自动补成锚点。
     */
    private static LocalDate day(Integer delta) {
        return delta == null ? null : ANCHOR.plusDays(delta);
    }
}
