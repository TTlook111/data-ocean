package com.dataocean.module.governance.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;

import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/**
 * 以同源修订验证分子条件、缺失列及授权边界。
 */
class SemanticCatalogTest {
    /**
     * 计算树中的键须是稳定编号，分母没有条件。
     */
    @Test
    void scopesConditionToNumerator() {
        var mapper = JsonMapper.builder().build();
        var key = new GovernanceTargetVO("1", "COLUMN", "2");
        var status = new GovernanceTargetVO("1", "COLUMN", "3");
        var id = new GovernanceFactVO(key, "10", 1, "4", "s.events.id", mapper.createObjectNode(), List.of());
        var details = mapper.createObjectNode().put("zeroMeaning", "未登记").put("privateNote", "原件");
        var flag = new GovernanceFactVO(status, "11", 1, "4", "s.events.flag", details, List.of());
        var rule = mapper.createObjectNode()
                .put(
                        "rule",
                        "COUNT(DISTINCT CASE WHEN events.flag = 'A' THEN events.id END) / COUNT(DISTINCT events.id)");
        rule.putObject("metricRules").putArray("dimensionFieldIds");
        var metric = new GovernanceFactVO(
                new GovernanceTargetVO("1", "METRIC", "2"), "12", 1, "4", "完成率", rule, List.of(key, status));
        var tree = mapper.valueToTree(SemanticCatalog.from(List.of(metric, flag, id, id)));
        assertThat(tree.at("/concepts/2/expression/arguments/0/arguments/0/operator")
                        .asString())
                .isEqualTo("WHEN_EQUAL");
        assertThat(tree.at("/concepts/2/expression/arguments/1/arguments/0/value")
                        .asString())
                .isEqualTo("2");
        assertThat(tree.at("/concepts/2/dimensions").isArray()).isTrue();
        // 按当前字段传递原值，内部原件和相邻列不进入公开的业务约束。
        assertThat(tree.at("/concepts/1/usageFacts/0/path").asString()).isEqualTo("zeroMeaning");
        assertThat(tree.at("/concepts/1/usageFacts/0/value").asString()).isEqualTo("未登记");
        assertThat(tree.toString()).doesNotContain("原件");
        var incomplete = SemanticCatalog.from(List.of(metric, id)).concepts().get(1);
        assertThat(incomplete.expression()).isNull();
        assertThat(incomplete.missing()).containsExactly("COLUMN:1:3");
        var other = new GovernanceFactVO(key, "15", 1, "4", "s.events.id", mapper.createObjectNode(), List.of());
        assertThatThrownBy(() -> SemanticCatalog.from(List.of(id, other))).isInstanceOf(IllegalArgumentException.class);
    }
}
