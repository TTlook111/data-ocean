package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.RerankDecision;
import com.dataocean.module.query.service.QueryProtocol.RerankOrder;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 候选排序不能创造、替换或丢弃正式知识片段。
 */
class QueryRerankingTest {

    /**
     * 使用与发布规则格式一致的指标内容。
     */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * 使用两个有效同源片段的固定身份。
     */
    private final List<Hit> hits = List.of(new Hit("1", 0, "a"), new Hit("2", 0, "b"));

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
