package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.dataocean.common.ErrorVO.FieldErrorVO;
import com.dataocean.common.exception.FieldValidationException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.governance.service.DefinitionReview;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/**
 * 验证单位缺口由字段的治理声明决定。
 */
class GovernanceContentTest {

    /**
     * 数量或金额可以出现在编码解释中，计量要求也可以没有行业关键词。
     */
    @Test
    void confirmsOnlyExplicitUnitRequirements() {
        var mapper = JsonMapper.builder().build();
        var review = org.mockito.Mockito.mock(DefinitionReview.class);
        var allowed = new DefinitionReview.ContentDecision(java.util.List.of());
        var missing = new DefinitionReview.ContentDecision(java.util.List.of(DefinitionReview.Missing.unit));
        org.mockito.Mockito.when(review.content(org.mockito.ArgumentMatchers.any()))
                .thenReturn(allowed, allowed, missing, allowed);
        var content = new GovernanceContent(new JsonCodec(mapper), review);
        var flag = mapper.createObjectNode().put("meaning", "是否已核销维修金额");
        content.confirm(true, "tinyint(1)", content.normalize(true, flag), "");
        flag.put("unitRequirement", "OPTIONAL");
        content.confirm(true, "tinyint(1)", content.normalize(true, flag), "");

        var reading = mapper.createObjectNode().put("meaning", "仪表读数").put("unitRequirement", "REQUIRED");
        assertThatExceptionOfType(FieldValidationException.class)
                .isThrownBy(() -> content.confirm(true, "decimal(12,3)", content.normalize(true, reading), ""))
                .satisfies(error -> assertThat(error.getFields())
                        .extracting(FieldErrorVO::getField)
                        .containsExactly("draft.content.unit"));
        reading.put("unit", "按计量单位列记录");
        content.confirm(true, "decimal(12,3)", content.normalize(true, reading), "");
    }
}
