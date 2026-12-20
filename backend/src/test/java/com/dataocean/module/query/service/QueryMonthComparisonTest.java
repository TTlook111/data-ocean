package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 校验比较结果的业务精度、基准方向和缺测。
 */
class QueryMonthComparisonTest {

    /**
     * 仅核验绑定月份和物理行顺序，计算结果由 Python 测试覆盖。
     */
    @Test
    void keepsBoundOrderRegardlessOfSourceOrder() {
        var pair = new QueryMonthComparison(YearMonth.of(2026, 10), YearMonth.of(2026, 11));
        var data = result(List.of(List.of("2026-11", "70833.16"), List.of("2026-10", "70479.90")));
        pair.orderRows(data);

        assertThat(data.getRows()).containsExactly(List.of("2026-10", "70479.90"), List.of("2026-11", "70833.16"));
    }

    /**
     * 无记录与实际为零的月份保留原始差异。
     */
    @Test
    void distinguishesMissingFromZeroBaseline() {
        var pair = new QueryMonthComparison(YearMonth.of(2026, 11), YearMonth.of(2026, 10));
        var missing = result(List.of(List.of("2026-10", "9.20")));
        pair.orderRows(missing);
        assertThat(missing.getRows()).containsExactly(Arrays.asList("2026-11", null), List.of("2026-10", "9.20"));

        var zero = result(List.of(List.of("2026-10", "9.20"), List.of("2026-11", "0.00")));
        pair.orderRows(zero);
        assertThat(zero.getRows().get(0)).containsExactly("2026-11", "0.00");
    }

    /**
     * 基期可能晚于目标期，联接适用期须覆盖真实窗口的两端。
     */
    @ParameterizedTest
    @CsvSource({"2024-02-01,2025-01-31", "2025-01-01,2024-02-29"})
    void spansBothNaturalMonths(String start, String end) {
        var pair = QueryMonthComparison.from(new TimeSelection(null, "MONTH_COMPARE", start, end, false));
        assertThat(pair.firstDay()).isEqualTo("2024-02-01");
        assertThat(pair.lastDay()).isEqualTo("2025-01-31");
        assertThat(pair.base().toString()).isEqualTo(start.substring(0, 7));
    }

    /**
     * 日期格式错误与窗口伪造在执行前阻断。
     */
    @ParameterizedTest
    @CsvSource({
        ",2024-02-29,false",
        "2024-01-01,,false",
        "2024-01-01,2024-02-29,true",
        "2024-01-02,2024-02-29,false",
        "2024-01-01,2024-02-28,false",
        "2024-02-01,2024-02-29,false",
        "2024-01-01,2025-02-29,false"
    })
    void rejectsInvalidWindows(String start, String end, boolean defaulted) {
        var time = new TimeSelection(null, "MONTH_COMPARE", start, end, defaulted);
        assertThatThrownBy(() -> QueryMonthComparison.from(time)).isInstanceOf(QueryFailure.class);
    }

    /**
     * 空行、越界月份、重复标签或截断都会令快照无法安全交付。
     */
    @Test
    void refusesAmbiguousRowsBeforeReordering() {
        var pair = new QueryMonthComparison(YearMonth.of(2024, 1), YearMonth.of(2024, 2));
        var valid = List.of("2024-01", "1");
        var truncated = result(List.of(valid));
        truncated.setTruncated(true);
        for (var data : List.of(
                truncated,
                result(Arrays.asList(valid, null)),
                result(List.of(valid, valid)),
                result(List.of(List.of("2024-01"))),
                result(List.of(List.of("2024-03", "1"))))) {
            assertThatThrownBy(() -> pair.orderRows(data)).isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 构造与正式执行一致、单位已经核验的分月结果。
     */
    private QueryDataVO result(List<List<String>> rows) {
        return new QueryDataVO(
                List.of(new QueryColumnVO(QueryMonthComparison.COLUMN, "业务月份"), new QueryColumnVO("value", "净实收")),
                rows,
                false,
                "元",
                "正式月份范围",
                null,
                null);
    }
}
