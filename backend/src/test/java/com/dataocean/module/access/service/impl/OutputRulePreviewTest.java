package com.dataocean.module.access.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.entity.dto.OutputRuleDTO;
import com.dataocean.module.access.entity.po.OutputRulePO;
import com.dataocean.module.access.mapper.AccessReadMapper;
import com.dataocean.module.access.mapper.AccessReadMapper.RuleSourceUse;
import com.dataocean.module.access.mapper.OutputRuleMapper;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.iam.entity.vo.ImpactCountVO;
import com.dataocean.module.iam.entity.vo.ImpactPreviewVO;
import com.dataocean.module.iam.service.ReviewService;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 核对共用签名、拟保存正文以及从同一次读取产生的逐源明细和总数。
 */
@ExtendWith(MockitoExtension.class)
class OutputRulePreviewTest {

    /**
     * 仅编辑核对需要回读现有规则修订。
     */
    @Mock
    private OutputRuleMapper rules;

    /**
     * 提供已按来源聚合的实际引用。
     */
    @Mock
    private AccessReadMapper reads;

    /**
     * 通用核对签名边界。
     */
    @Mock
    private ReviewService reviews;

    /**
     * 从真实服务入口验证新增与编辑两条路径。
     */
    @InjectMocks
    private AccessConfigurationServiceImpl configuration;

    /**
     * 保留通用预览传入的字段，单独验证规则专用视图的组装。
     */
    private void signPreview() {
        when(reviews.preview(anyString(), anyString(), nullable(Integer.class), any(), anyList(), anyList(), anyList()))
                .thenAnswer(call -> new ImpactPreviewVO(
                        call.getArgument(0),
                        call.getArgument(1),
                        call.getArgument(2),
                        "14",
                        "test-review",
                        call.getArgument(4),
                        call.getArgument(5),
                        call.getArgument(6)));
    }

    /**
     * 新建不读取其他数据源。显示能力与待存正文一致，规则名称不参与判断。
     */
    @Test
    void previewsNewRuleWithoutEnumeratingSources() {
        signPreview();
        var input = new OutputRuleDTO();
        input.setName("采购成本");
        input.setContent("不得返回客户收货地址");

        var result = configuration.previewRule(null, input);

        assertThat(result.isQueryExecutable()).isFalse();
        assertThat(result.getAction()).isEqualTo("OUTPUT_RULE_CREATE");
        assertThat(result.getReviewToken()).isEqualTo("test-review");
        assertThat(result.getSources()).isEmpty();
        assertThat(result.getWarnings()).anyMatch(warning -> warning.contains("无法在对应数据源问数"));
        assertThat(result.getWarnings()).anyMatch(warning -> warning.contains(OutputRuleSupport.CUSTOMER_PHONE));

        // 客户电话正文进入执行能力后，预览和问数共用同一个判定。
        input.setContent(OutputRuleSupport.CUSTOMER_PHONE);
        var supported = configuration.previewRule(null, input);
        assertThat(supported.isQueryExecutable()).isTrue();
        assertThat(supported.getWarnings()).isEmpty();
        verifyNoInteractions(rules, reads);
    }

    /**
     * 编辑按新正文判定，逐源的两类引用与原有接口的总数相符。
     */
    @Test
    void evaluatesProposedContentAndTotalsTheSameSourceRows() {
        signPreview();
        var row = new OutputRulePO();
        row.setVersion(3);
        row.setContent("旧限制");
        when(rules.selectById(9L)).thenReturn(row);
        when(reads.activeRuleSources(9L))
                .thenReturn(
                        List.of(new RuleSourceUse(9007199254740993L, "库存", 2, 1), new RuleSourceUse(11, "能耗", 0, 3)));
        var input = new OutputRuleDTO();
        input.setExpectedVersion(3);
        input.setContent(" 不得返回商品采购成本或采购单价。 ");

        var result = configuration.previewRule(9L, input);

        assertThat(result.isQueryExecutable()).isTrue();
        assertThat(result.getAction()).isEqualTo("OUTPUT_RULE_EDIT");
        assertThat(result.getBaseVersion()).isEqualTo(3);
        assertThat(result.getSources()).hasSize(2);
        assertThat(result.getSources().get(0).getSource().getId()).isEqualTo("9007199254740993");
        assertThat(result.getSources().get(0).getPersonalGrants()).isEqualTo(2);
        assertThat(result.getSources().get(0).getDepartmentConfigurations()).isEqualTo(1);
        assertThat(result.getAffected()).extracting(ImpactCountVO::getCount).containsExactly(2, 4);
    }

    /**
     * 过期提案在签名和来源读取前失败。
     */
    @Test
    void rejectsStaleVersionBeforeLookingUpReferences() {
        var row = new OutputRulePO();
        row.setVersion(3);
        when(rules.selectById(9L)).thenReturn(row);
        var input = new OutputRuleDTO();
        input.setExpectedVersion(2);
        assertThatThrownBy(() -> configuration.previewRule(9L, input)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(reads, reviews);
    }
}
