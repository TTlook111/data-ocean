package com.dataocean.module.governance.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.MetricCheck;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.MetricDefinition;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.StructureRef;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

/**
 * 正式指标判重内部接口只接收约定的有界 JSON 回执。
 */
class DefinitionReviewTest {

    /**
     * 通过实际 RestClient 消息转换核对 Python 返回的判重决定。
     */
    @Test
    void acceptsOnlyTheReportedMetricDecision() {
        var result = review("{\"decisions\":[\"DISTINCT\"],\"matches\":[[]]}").compareMetrics(input());
        assertThat(result.decisions()).containsExactly(MetricCheck.DISTINCT);
    }

    /**
     * Python 证明重复时须定位在本页获准读取的真实定义集合内。
     */
    @Test
    void verifiesReportedMatchWithinAuthorizedPage() {
        var request = input();
        var page = new DefinitionReview.MetricReview(request.proposals(), request.proposals(), List.of(), true);
        var result = review("{\"decisions\":[\"DUPLICATE\"],\"matches\":[[0]]}").compareMetrics(page);
        assertThat(result.decisions()).containsExactly(MetricCheck.DUPLICATE);
        assertThatThrownBy(() -> review("{\"decisions\":[\"DUPLICATE\"],\"matches\":[[1]]}")
                        .compareMetrics(page))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 授权覆盖未核全时不能接受无重复回执，前页待核实可以被后页真实命中消解。
     */
    @Test
    void rejectsReceiptContradictingKnownCoverage() {
        var proposals = input().proposals();
        var incomplete = new DefinitionReview.MetricReview(proposals, List.of(), List.of(), false);
        var previous = new DefinitionReview.MetricReview(proposals, List.of(), List.of(MetricCheck.UNVERIFIED), true);
        for (var request : List.of(incomplete, previous)) {
            // 平台仅检查已知范围的完整性和回执连续性。
            assertThatThrownBy(() -> review("{\"decisions\":[\"DISTINCT\"],\"matches\":[[]]}")
                            .compareMetrics(request))
                    .isInstanceOf(BizIllegalException.class);
            assertThat(review("{\"decisions\":[\"UNVERIFIED\"],\"matches\":[[]]}")
                            .compareMetrics(request)
                            .decisions())
                    .containsExactly(MetricCheck.UNVERIFIED);
        }
        var matched = new DefinitionReview.MetricReview(proposals, proposals, List.of(MetricCheck.UNVERIFIED), false);
        assertThat(review("{\"decisions\":[\"DUPLICATE\"],\"matches\":[[0]]}")
                        .compareMetrics(matched)
                        .decisions())
                .containsExactly(MetricCheck.DUPLICATE);
    }

    /**
     * 多余字段、未知状态、空项及错位数量均不能成为已核实的判重结果。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"decisions\":[],\"matches\":[[]]}",
                "{\"decisions\":[null],\"matches\":[[]]}",
                "{\"decisions\":[\"UNKNOWN\"],\"matches\":[[]]}",
                "{\"decisions\":[\"DISTINCT\"],\"matches\":[[]],\"extra\":true}",
                "{\"decisions\":[\"DISTINCT\"],\"decisions\":[\"DUPLICATE\"],\"matches\":[[]]}",
                "{\"decisions\":[\"DUPLICATE\"],\"matches\":[[]]}",
                "{\"decisions\":[\"DISTINCT\"],\"matches\":[[0]]}"
            })
    void rejectsInvalidMetricReceipts(String response) {
        assertThatThrownBy(() -> review(response).compareMetrics(input())).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 固定的候选只包含计算公式、稳定字段和结构化规则。
     */
    private DefinitionReview.MetricReview input() {
        var definition = new MetricDefinition(
                "SUM(ledger.amount)",
                List.of("11"),
                new MetricRulesDTO("NONE", null, List.of(), "NONE", null, null),
                List.of(new StructureRef("1", "8", "11", "9", "ledger.amount", "decimal")));
        return new DefinitionReview.MetricReview(List.of(definition), List.of(), List.of(), true);
    }

    /**
     * 复用内部客户端边界，测试中禁止访问实际模型或业务数据库。
     */
    private DefinitionReview review(String response) {
        var beans = new DefaultListableBeanFactory();
        var client = RestClient.builder()
                .baseUrl("http://127.0.0.1")
                .requestInterceptor((request, body, execution) -> {
                    // 请求只能携带所需的判重证据，不传业务说明、连接或原始资料。
                    assertThat(request.getURI().getPath()).isEqualTo("/internal/v1/tasks/governance/metric-review");
                    assertThat(new String(body, StandardCharsets.UTF_8))
                            .contains("SUM(ledger.amount)", "fieldId", "complete")
                            .doesNotContain("meaning", "usage", "apiKey");
                    var result = new MockClientHttpResponse(response.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    result.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return result;
                })
                .build();
        beans.registerSingleton("client", client);
        return new DefinitionReview(beans.getBeanProvider(RestClient.class));
    }
}
