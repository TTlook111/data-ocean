package com.dataocean.module.access.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.entity.po.AccessGrantPO;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 覆盖联合审批等待、改派失效及整单终止路径。
 */
class AccessRequestDecisionTest extends AccessRequestFixture {

    /**
     * 只有最后一项确认且全部输出规则仍可用时才发放两个来源。
     */
    @Test
    void defersJointGrantsUntilEveryItemIsApproved() {
        var approval = action("APPROVE", 11L);
        service.preview(7L, approval);
        var result = service.act(7L, command, approval);

        assertThat(result.getVersion()).isEqualTo(5);
        assertThat(first.getState()).isEqualTo("APPROVED");
        assertThat(second.getState()).isEqualTo("PENDING");
        verifyNoInteractions(grants);
        verify(reads).rememberHandler(11L, 3L, 5);
        verify(reads).addItemRule(11L, 5L, 1);

        var last = action("APPROVE", 12L);
        service.preview(7L, last);
        service.act(7L, "1e0cfba7-b35f-490f-8b1f-e718768cbff0", last);

        assertThat(List.of(first, second))
                .extracting(item -> item.getState())
                .containsExactly("EFFECTIVE", "EFFECTIVE");
        verify(grants).insert(argThat((AccessGrantPO row) -> row.getItemId() == 11L));
        verify(grants).insert(argThat((AccessGrantPO row) -> row.getItemId() == 12L));
        verify(audits, times(2)).record(any());
    }

    /**
     * 预览时已通过，确认时其他来源停用必须中止整单发放。
     */
    @Test
    void rechecksEarlierSourceBeforeGrantingLastItem() {
        first.setState("APPROVED");
        var last = action("APPROVE", 12L);
        service.preview(7L, last);
        when(sources.source(101L)).thenReturn(null);

        assertThatThrownBy(() -> service.act(7L, command, last))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("不可授予");
        verifyNoInteractions(grants, audits);
        verify(reads, never()).revision(anyLong(), anyInt(), any(), anyLong(), any());
    }

    /**
     * 审批资格、整单修订和申请人状态必须在确认时仍成立。
     */
    @ParameterizedTest
    @ValueSource(strings = {"自身审批", "已改派", "修订变化", "申请人停用", "签名缺失", "规则缺失"})
    void rejectsStaleConfirmation(String cause) {
        var input = action("APPROVE", 11L);
        service.preview(7L, input);
        switch (cause) {
            case "自身审批" -> login(2L);
            case "已改派" -> when(reads.eligible(3L)).thenReturn(false);
            case "修订变化" -> request.setVersion(6);
            case "申请人停用" -> when(users.account(2L)).thenReturn(null);
            case "签名缺失" -> input.setReviewToken(" ");
            case "规则缺失" -> when(rules.selectByIds(List.of(5L))).thenReturn(List.of());
            default -> throw new AssertionError(cause);
        }

        assertThatThrownBy(() -> service.act(7L, command, input)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(grants, audits);
        assertThat(first.getState()).isEqualTo("PENDING");
    }

    /**
     * 联合审批驳回后同步关闭待生效项，独立审批已生效的另一项不受影响。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectionClosesOnlyJointSiblings(boolean joint) {
        request.setJoint(joint);
        first.setState(joint ? "APPROVED" : "EFFECTIVE");
        var input = action("REJECT", 12L);
        service.preview(7L, input);
        service.act(7L, command, input);

        assertThat(second.getState()).isEqualTo("REJECTED");
        assertThat(first.getState()).isEqualTo(joint ? "WITHDRAWN" : "EFFECTIVE");
        verifyNoInteractions(grants);
        verify(reads).revision(eq(7L), eq(5), eq("REJECT"), eq(3L), anyString());
    }

    /**
     * 已有结论或已生效时，不能借组合调整或撤回绕开撤销流程。
     */
    @Test
    void cannotReplanOrWithdrawEffectiveGroup() {
        when(reads.hasDecisions(7L)).thenReturn(true);
        var plan = action("PLAN", 11L);
        assertThatThrownBy(() -> service.preview(7L, plan)).hasMessageContaining("不能调整");
        login(2L);
        first.setState("EFFECTIVE");
        var withdrawal = action("WITHDRAW", 12L);

        assertThatThrownBy(() -> service.act(7L, command, withdrawal)).hasMessageContaining("授权撤销");
        verifyNoInteractions(grants, audits);
    }
}
