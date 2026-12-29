package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.ErrorVO.FieldErrorVO;
import com.dataocean.common.exception.FieldValidationException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.governance.service.DefinitionReview;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 治理草稿要保留编码身份，拒绝不完整、重复或不可还原的映射。
 */
class GovernanceMappingRecoveryTest {
    /**
     * 治理适用性判定服务。
     */
    private final DefinitionReview decisions = mock(DefinitionReview.class);

    /**
     * 真实 JSON 传输格式。
     */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /**
     * 实际字段约束和错误定位。
     */
    private final GovernanceContent content = new GovernanceContent(new JsonCodec(mapper), decisions);
    /**
     * 前导零和大小写属于编码本身，别名只清除外层空白，空映射不进入确认事实。
     */
    @Test
    void preservesExactCodeAndExplicitAliases() {
        var raw = mapper.readTree(
                """
        {"valueMappings":[{"code":" 01 ","meaning":"观测","queryAliases":"  实测；观测值  "},{"code":"1","meaning":"估计","queryAliases":" "},{"code":"a","meaning":"报告"},{"code":"A","meaning":"备案"}]}
        """);
        var saved = content.normalize(true, raw);
        var entries = saved.path("valueMappings");
        assertThat(entries.size()).isEqualTo(4);
        assertThat(entries.get(0).path("code").asString()).isEqualTo("01");
        assertThat(entries.get(1).path("code").asString()).isEqualTo("1");
        assertThat(entries.get(0).path("queryAliases").asString()).isEqualTo("实测；观测值");
        assertThat(entries.get(1).has("queryAliases")).isFalse();
        assertThat(content.normalize(true, saved)).isEqualTo(saved);
        assertThat(content.normalize(true, mapper.readTree("{\"valueMappings\":[]}"))
                        .has("valueMappings"))
                .isFalse();
    }

    /**
     * 指出原始数据的确切行，不能把数字、空白或重复码静默转成合法业务解释。
     */
    @ParameterizedTest
    @ValueSource(strings = {"重复", "数值", "空白", "空行", "别名类型", "别名过长", "编码过长", "说明过长", "过多"})
    void locatesMalformedMappingWithoutAcceptingPartialRows(String problem) {
        var raw = mapper.createObjectNode();
        var entries = raw.putArray("valueMappings");
        entries.addObject().put("code", "01").put("meaning", "第一种");
        var row = entries.addObject().put("code", "02").put("meaning", "第二种");
        switch (problem) {
            case "重复" -> row.put("code", " 01 ");
            case "数值" -> row.put("code", 2);
            case "空白" -> row.put("meaning", " ");
            case "空行" -> entries.set(1, mapper.nullNode());
            case "别名类型" -> row.put("queryAliases", 123);
            case "别名过长" -> row.put("queryAliases", "名".repeat(401));
            case "编码过长" -> row.put("code", "项".repeat(161));
            case "说明过长" -> row.put("meaning", "述".repeat(401));
            case "过多" -> {
                // 过量记录不截断，整组返回修正。
                for (int i = 2; i < 201; i++)
                    entries.addObject().put("code", "c" + i).put("meaning", "测试");
            }
            default -> throw new AssertionError(problem);
        }
        assertThatThrownBy(() -> content.normalize(true, raw))
                .isInstanceOfSatisfying(FieldValidationException.class, error -> {
                    var field = error.getFields().get(0).getField();
                    assertThat(field)
                            .startsWith(
                                    "过多".equals(problem)
                                            ? "draft.content.valueMappings"
                                            : "draft.content.valueMappings[1]");
                });
    }

    /**
     * 表和字段确认分别保留所有缺项；不支持的时区须额外定位到时区输入。
     */
    @Test
    void reportsMissingFieldsAndInvalidTimeZoneTogether() {
        var missing = List.of(
                DefinitionReview.Missing.meaning,
                DefinitionReview.Missing.unit,
                DefinitionReview.Missing.valueDescription,
                DefinitionReview.Missing.timeSemantics);
        when(decisions.content(any()))
                .thenReturn(
                        new DefinitionReview.ContentDecision(missing, List.of()),
                        new DefinitionReview.ContentDecision(
                                List.of(DefinitionReview.Missing.purpose, DefinitionReview.Missing.rowGrain),
                                List.of()));
        var raw = mapper.createObjectNode().put("businessTimeZone", "Missing/Zone");
        assertThatThrownBy(() -> content.confirm(true, "date", raw, ""))
                .isInstanceOfSatisfying(FieldValidationException.class, error -> assertThat(error.getFields())
                        .extracting(FieldErrorVO::getField)
                        .containsExactly(
                                "draft.content.meaning",
                                "draft.content.unit",
                                "draft.content.valueDescription",
                                "draft.content.timeSemantics",
                                "draft.content.businessTimeZone"));
        assertThatThrownBy(() -> content.confirm(false, null, mapper.createObjectNode(), ""))
                .isInstanceOfSatisfying(FieldValidationException.class, error -> assertThat(error.getFields())
                        .extracting(FieldErrorVO::getField)
                        .containsExactly("draft.content.purpose", "draft.content.rowGrain"));
    }
}
