package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO.Point;
import com.dataocean.module.knowledge.service.KnowledgeMetricComparison;
import com.dataocean.module.query.entity.vo.QueryDataVO;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 对只读观测与独立预期的边界做固定回归，不使用模型回包作为期望。
 */
class CandidateMetricExecutorTest {

    /**
     * 单日净能耗按十进制比较，保留源精度，错误单位和错值分别失败。
     */
    @Test
    void comparesEnergyAndUnitIndependently() throws SQLException {
        var date = LocalDate.of(2026, 11, 20);
        var rule = new KnowledgeMetricRuleDTO("9", date, date, List.of());
        var data = new QueryDataVO(List.of(), List.of(List.of("9.250")), false, "kWh", "", null, null);
        var actual = CandidateMetricExecutor.observed(rule, data);
        var expected = new KnowledgeMetricValuesDTO("kWh", List.of(new Point(date, "VALUE", "9.25")));
        KnowledgeMetricComparison.requireExpected(rule, expected);
        assertThat(actual.getPoints().get(0).getValue()).isEqualTo("9.250");
        assertThat(KnowledgeMetricComparison.matches(expected, actual)).isTrue();
        assertThat(KnowledgeMetricComparison.matches(new KnowledgeMetricValuesDTO("MWh", expected.getPoints()), actual))
                .isFalse();
        assertThat(KnowledgeMetricComparison.matches(
                        new KnowledgeMetricValuesDTO("kWh", List.of(new Point(date, "VALUE", "-9.25"))), actual))
                .isFalse();
    }

    /**
     * 有零值、SQL 空值和缺日的窗口逐日对账，重复或越界行不能被吞掉。
     */
    @Test
    void distinguishesZeroNullAndMissingOnTheirBusinessDates() throws SQLException {
        var first = LocalDate.of(2026, 11, 16);
        var rule = new KnowledgeMetricRuleDTO("5", first, first.plusDays(6), List.of());
        var data = new QueryDataVO(
                List.of(),
                List.of(List.of("2026-11-18", "0"), Arrays.asList("2026-11-19", null), List.of("2026-11-20", "85")),
                false,
                "箱",
                "",
                null,
                null);
        var actual = CandidateMetricExecutor.observed(rule, data);
        var expected = new KnowledgeMetricValuesDTO(
                "箱",
                List.of(
                        new Point(first, "MISSING", null),
                        new Point(first.plusDays(1), "MISSING", null),
                        new Point(first.plusDays(2), "VALUE", "0"),
                        new Point(first.plusDays(3), "NULL", null),
                        new Point(first.plusDays(4), "VALUE", "85"),
                        new Point(first.plusDays(5), "MISSING", null),
                        new Point(first.plusDays(6), "MISSING", null)));
        KnowledgeMetricComparison.requireExpected(rule, expected);
        assertThat(KnowledgeMetricComparison.matches(expected, actual)).isTrue();
        var wrong = new java.util.ArrayList<>(expected.getPoints());
        wrong.set(2, new Point(first.plusDays(2), "MISSING", null));
        assertThat(KnowledgeMetricComparison.matches(new KnowledgeMetricValuesDTO("箱", wrong), actual))
                .isFalse();
        wrong.set(2, new Point(first.plusDays(1), "VALUE", "0"));
        assertThatThrownBy(
                        () -> KnowledgeMetricComparison.requireExpected(rule, new KnowledgeMetricValuesDTO("箱", wrong)))
                .isInstanceOf(BizIllegalException.class);
        data.setRows(List.of(List.of("2026-11-18", "1"), List.of("2026-11-18", "2")));
        assertThatThrownBy(() -> CandidateMetricExecutor.observed(rule, data)).isInstanceOf(SQLException.class);
        data.setRows(List.of(List.of("2026-11-23", "1")));
        assertThatThrownBy(() -> CandidateMetricExecutor.observed(rule, data)).isInstanceOf(SQLException.class);
    }
}
