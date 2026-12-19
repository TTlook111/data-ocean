package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.RerankDecision;
import com.dataocean.module.query.service.QueryProtocol.RerankOrder;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;

/**
 * 候选排序不能创造、替换或丢弃正式知识片段。
 */
class QueryRerankingTest {

    /**
     * 使用两个有效同源片段的固定身份。
     */
    private final List<Hit> hits = List.of(new Hit("1", 0, "a"), new Hit("2", 0, "b"));

    /**
     * 模拟同一来源的近义指标进入已核验候选，第十位才有完整名称。
     */
    @Test
    void keepsNamedMetricBeyondThePlanningWindow() {
        var recalled = IntStream.range(0, 12)
                .mapToObj(i -> evidence(i, i == 9 ? "净能耗" : "能耗"))
                .toList();
        var selected = QueryTableSelection.metricScope(recalled, "上月份净能耗", null);
        assertThat(selected.bases())
                .hasSize(8)
                .startsWith(recalled.get(9), recalled.get(0))
                .endsWith(recalled.get(6));
        assertThat(QueryTableSelection.metricScope(recalled, "上月", "净能耗").bases())
                .isEqualTo(selected.bases());
        assertThat(QueryTableSelection.metricScope(recalled, "本月有哪些指标", null).bases())
                .isEqualTo(recalled.subList(0, 8));
        assertThat(QueryTableSelection.metricScope(recalled.subList(0, 8), "能耗", null)
                        .bases())
                .isEqualTo(recalled.subList(0, 8));
        assertThatThrownBy(() -> QueryTableSelection.metricScope(recalled, "能耗", null))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 每份片段有独立指标修订，正文不能代替已确认的指标名称。
     */
    private Basis evidence(int index, String name) {
        var id = Integer.toString(index + 1);
        var fact = new GovernanceFactVO(new GovernanceTargetVO("1", "METRIC", id), id, 1, "1", name, null, List.of());
        return new Basis(null, null, index, "净能耗示例", Map.of(), Map.of(), Map.of(id, fact), Map.of());
    }

    /**
     * 重复、遗漏、越界和空回执都回退到原召回顺序。
     */
    @ParameterizedTest
    @NullSource
    @MethodSource("malformedOrders")
    void preservesRecallForMalformedOrder(RerankOrder order) {
        assertThat(QueryReranking.decide(hits, order)).isEqualTo(new RerankDecision(hits, false));
    }

    /**
     * 三种无效的排序索引均不能成为后续规划依据。
     */
    static Stream<RerankOrder> malformedOrders() {
        return Stream.of(new RerankOrder(List.of(0, 0)), new RerankOrder(List.of(0)), new RerankOrder(List.of(1, 2)));
    }

    /**
     * 只对同一批身份应用已保存顺序，同编号不同摘要要拒绝。
     */
    @Test
    void restoresOnlyTheSameVerifiedFragments() {
        var before = List.of(mock(Basis.class), mock(Basis.class));
        var result = QueryReranking.decide(hits, new RerankOrder(List.of(1, 0)));
        assertThat(result.applied()).isTrue();
        assertThat(QueryReranking.restore(hits, before, result)).containsExactly(before.get(1), before.get(0));
        assertThatThrownBy(
                        () -> QueryReranking.restore(List.of(hits.get(0), new Hit("2", 0, "changed")), before, result))
                .isInstanceOf(QueryFailure.class);
    }
}
