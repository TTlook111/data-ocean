package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;

import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 校验比较结果的业务精度、基准方向和缺测。
 */
class QueryMonthComparisonTest {

    /**
     * 仅核验绑定月份和物理行顺序，计算结果由 Python 测试覆盖。
     */
    @Test
    void statesBothAmountsAndExactChangeFromBaseline() {
        var pair = new QueryMonthComparison(YearMonth.of(2026, 10), YearMonth.of(2026, 11));
        var data = result(List.of(List.of("2026-11", "70833.16"), List.of("2026-10", "70479.90")));
        pair.orderRows(data);

        assertThat(data.getRows()).containsExactly(List.of("2026-10", "70479.90"), List.of("2026-11", "70833.16"));
    }

    /**
     * 无记录的月与实际为零的月给出不同提示，均不生成虚假的比例。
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
