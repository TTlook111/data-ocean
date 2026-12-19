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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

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
     * 模拟同一来源的近义指标进入已核验候选，第十位才有完整名称。
     */
    @Test
    void keepsNamedMetricBeyondThePlanningWindow() {
        var recalled = IntStream.range(0, 12)
                .mapToObj(i -> evidence(i, i == 9 ? "净能耗" : "能耗"))
                .toList();
        var selected = QueryTableSelection.metricScope(recalled, "上月份净能耗", null, true);
        assertThat(selected.bases())
                .hasSize(8)
                .startsWith(recalled.get(9), recalled.get(0))
                .endsWith(recalled.get(6));
        assertThat(QueryTableSelection.metricScope(recalled, "上月", "净能耗", false).bases())
                .isEqualTo(selected.bases());
        assertThat(QueryTableSelection.metricScope(recalled, "本月有哪些指标", null, true)
                        .bases())
                .isEqualTo(recalled.subList(0, 8));
        assertThat(QueryTableSelection.metricScope(recalled.subList(0, 8), "能耗", null, true)
                        .bases())
                .isEqualTo(recalled.subList(0, 8));
        assertThatThrownBy(() -> QueryTableSelection.metricScope(recalled, "能耗", null, true))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 没有重排时，原话只有量词而没有完整指标名称，仍须把低位同单位口径交给规划核对。
     */
    @ParameterizedTest
    @ValueSource(strings = {"共处理了多少台报修设备？", "已检修的设备有几台？"})
    void retainsLowerRankedCountWithoutChoosingBetweenMatchingMetrics(String question) {
        var recalled = IntStream.range(0, 12)
                .mapToObj(i -> switch (i) {
                    case 3 -> measured(i, "撤销设备数", "台");
                    case 9 -> measured(i, "设备数", "台");
                    default -> measured(i, "累计运行时长", "小时");
                })
                .toList();

        // 只腾出一个名额，保留原始相对次序和前七条；不能把同单位直接当作唯一答案。
        var selected = QueryTableSelection.metricScope(recalled, question, null, true);
        assertThat(selected.bases())
                .hasSize(8)
                .startsWith(recalled.subList(0, 7).toArray(Basis[]::new))
                .endsWith(recalled.get(9));
        assertThat(QueryTableSelection.metricScope(recalled, "报修设备", question, true)
                        .bases())
                .isEqualTo(selected.bases());
        assertThat(QueryTableSelection.metricScope(recalled, question, null, false)
                        .bases())
                .isEqualTo(recalled.subList(0, 8));
    }

    /**
     * 复合单位、大小写和特殊字符按实际固定单位核对，不把倍数或分母当成独立输出。
     */
    @ParameterizedTest
    @CsvSource({
        "需要多少 kWh,kWh,true",
        "每小时多少kWh,kW,false",
        "需要多少kWh,KWH,false",
        "消耗多少升/小时,升,false",
        "消耗多少升每小时,升,false",
        "每小时产出多少m³,m,false",
        "共计多少m²,m²,true",
        "测得多少U.X,U.X,true",
        "测得多少UAX,U.X,false"
    })
    void checksCompleteQuantityUnit(String question, String unit, boolean expected) {
        assertThat(QueryMetricOutput.asksForUnit(question, QueryMetricOutput.quantityOffsets(question), unit))
                .isEqualTo(expected);
    }

    /**
     * 单位不唯一、同单位过多或没有可信单位时，不用弱线索打乱窗口。
     */
    @Test
    void preservesFallbackWhenUnitsCannotDisambiguate() {
        var recalled = IntStream.range(0, 12)
                .mapToObj(i -> i < 2 ? measured(i, "用电量", "度") : measured(i, "工时", "小时"))
                .toList();
        var original = recalled.subList(0, 8);
        for (var question : List.of("多少度、多少小时", "共多少小时", "查看最近的记录")) {
            // 多个不同计量、十条同单位、未提单位分别回到原顺序。
            assertThat(QueryTableSelection.metricScope(recalled, question, null, true)
                            .bases())
                    .isEqualTo(original);
        }
        assertThat(QueryTableSelection.metricScope(recalled, "累计多少", "小时", true).bases())
                .isEqualTo(original);
    }

    /**
     * 仅指标的完整固定规则可补位，表列、缺失依赖和未确认单位不能提供证据。
     */
    @Test
    void ignoresNonMetricAndIncompleteEvidence() {
        var recalled = IntStream.range(0, 12)
                .mapToObj(i -> i < 8 ? measured(i, "平均耗时", "分钟/次") : measured(i, "耗时", "分钟"))
                .toList();
        var column = recalled.get(8).facts().get("9");
        column.getTarget().setKind("COLUMN");
        var missing = recalled.get(9).facts().get("10");
        missing.setDependencies(null);
        var unspecified = recalled.get(10).facts().get("11");
        unspecified.setContent(
                JSON.readTree(
                        """
                {"metricRules":{"dateMode":"NONE","unitMode":"NONE","fixedFilters":[]}}
                """));
        var invalid = recalled.get(11).facts().get("12");
        invalid.setContent(
                JSON.readTree(
                        """
                {"metricRules":{"dateMode":"BUSINESS_DAY","unitMode":"FIXED","unit":"分钟","fixedFilters":[]}}
                """));
        assertThat(QueryTableSelection.metricScope(recalled, "合计多少分钟", null, true)
                        .bases())
                .isEqualTo(recalled.subList(0, 8));
    }

    /**
     * 用固定的发布单位区分不同输出量，正文里出现的字面量不能提供匹配依据。
     */
    private Basis measured(int index, String label, String unit) {
        var basis = evidence(index, label);
        var content = JSON.createObjectNode();
        content.putObject("metricRules")
                .put("dateMode", "NONE")
                .put("unitMode", "FIXED")
                .put("unit", unit)
                .putArray("fixedFilters");
        basis.facts().get(Integer.toString(index + 1)).setContent(content);
        return basis;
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
