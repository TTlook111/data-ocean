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
     * 两个月金额、差额和百分比从对应月的实际返回值计算。
     */
    @Test
    void statesBothAmountsAndExactChangeFromBaseline() {
        var pair = new QueryMonthComparison(YearMonth.of(2026, 10), YearMonth.of(2026, 11));
        var data = result(List.of(List.of("2026-11", "70833.16"), List.of("2026-10", "70479.90")));
        pair.orderRows(data);

        assertThat(data.getRows()).containsExactly(List.of("2026-10", "70479.90"), List.of("2026-11", "70833.16"));
        assertThat(pair.summarize(data))
                .isEqualTo("2026-10 的净实收为 70479.90 元，2026-11 为 70833.16 元。"
                        + "以 2026-10 为基准，2026-11 增加 353.26 元。涨跌幅为 +0.5012%。");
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
        assertThat(pair.summarize(missing)).contains("2026-11 的净实收为 暂无数据", "无法计算差额和涨跌幅");

        var zero = result(List.of(List.of("2026-10", "9.20"), List.of("2026-11", "0.00")));
        pair.orderRows(zero);
        assertThat(pair.summarize(zero)).contains("以 2026-11 为基准，2026-10 增加 9.20 元", "基准月为零");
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
