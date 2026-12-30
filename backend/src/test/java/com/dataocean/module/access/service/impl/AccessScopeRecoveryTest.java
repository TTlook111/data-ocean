package com.dataocean.module.access.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.entity.po.AccessGrantPO;
import com.dataocean.module.access.entity.po.DepartmentSourcePO;
import com.dataocean.module.access.mapper.AccessReadMapper.GrantDetails;
import com.dataocean.module.access.mapper.DepartmentSourceMapper;
import com.dataocean.module.iam.entity.dto.VersionActionDTO;
import com.dataocean.module.iam.service.IdentityDirectory;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 验证个人与部门来源合并、整组撤销和停用后的授权收尾。
 */
class AccessScopeRecoveryTest extends AccessRequestFixture {
    /**
     * 执行正式授权归并及撤销。
     */
    private final AccessScopeServiceImpl scope = new AccessScopeServiceImpl(
            grants,
            requests,
            items,
            mock(DepartmentSourceMapper.class),
            reads,
            users,
            sources,
            facts,
            mutations,
            reviews,
            json);

    /**
     * 第一笔已生效个人授权。
     */
    private final AccessGrantPO one = grant(21L, 11L);

    /**
     * 第二笔已生效个人授权。
     */
    private final AccessGrantPO two = grant(22L, 12L);

    /**
     * 同一批撤销使用统一时刻。
     */
    private final LocalDateTime now = LocalDateTime.of(2026, 1, 2, 0, 0);
    /**
     * 按子项建立个人授权。
     */
    private AccessGrantPO grant(long id, long item) {
        var row = new AccessGrantPO();
        row.setId(id);
        row.setItemId(item);
        return row;
    }

    /**
     * 第一来源还有独立的部门授权，两者使用相同限制。
     */
    @BeforeEach
    void authorize() {
        first.setState("EFFECTIVE");
        second.setState("EFFECTIVE");
        when(reads.now()).thenReturn(now);
        when(grants.selectById(21L)).thenReturn(one);
        when(grants.selectList(any())).thenReturn(List.of(one, two));
        when(reads.personalSources(2L)).thenReturn(List.of(one, two));
        var department = new DepartmentSourcePO();
        department.setId(81L);
        department.setDepartmentId(90L);
        department.setSourceId(101L);
        when(users.department(90L)).thenReturn(new IdentityDirectory.Department(90L, "业务部", "ENABLED", 2, false));
        when(reads.departmentSources(2L)).thenReturn(List.of(department));
        when(reads.departmentRules(81L)).thenReturn(List.of(5L));
    }

    /**
     * 撤销预览指出仍可访问的来源，正式撤销只关闭同组个人授权。
     */
    @Test
    void revokesJointPersonalGrantsWithoutRemovingDepartmentAccess() {
        var current = scope.requireSource(2L, 101L);
        assertThat(current.getOrigins()).extracting(row -> row.getKind()).containsExactly("DEPARTMENT", "REQUEST");
        assertThat(current.getRules()).hasSize(1);
        scope.previewRevoke(21L, 4, "结束");
        verify(reviews)
                .preview(
                        eq("ACCESS_REVOKE"),
                        eq("21"),
                        eq(4),
                        any(),
                        any(),
                        any(),
                        eq(List.of("来源101 · 保留 业务部", "来源102 · 失去访问")));
        when(reads.grantDetails(List.of(21L, 22L))).thenReturn(List.of(ended(21L, 101L), ended(22L, 102L)));
        var input = new VersionActionDTO();
        input.setExpectedVersion(4);
        input.setReason("结束");
        input.setReviewToken("review");

        scope.revoke(21L, command, input);

        assertThat(List.of(one, two)).allSatisfy(row -> {
            // 同一撤销操作保留相同的办理时间和办理人。
            assertThat(row.getEndedAt()).isEqualTo(now);
            assertThat(row.getEndedBy()).isEqualTo(3L);
            assertThat(row.getEndReason()).isEqualTo("结束");
        });
        verify(grants).updateById(one);
        verify(grants).updateById(two);
        verify(reads).revision(eq(7L), eq(5), eq("REVOKE"), eq(3L), anyString());
        when(reads.personalSources(2L)).thenReturn(List.of());
        assertThat(scope.requireSource(2L, 101L).getOrigins()).hasSize(1);
        assertThatThrownBy(() -> scope.requireSource(2L, 102L)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> scope.previewRevoke(21L, 5, "结束")).hasMessageContaining("已结束");
    }

    /**
     * 提供撤销后回读的历史行，保留实际批准人和生效时间。
     */
    private GrantDetails ended(long id, long source) {
        return new GrantDetails(
                id,
                7L,
                5,
                true,
                2L,
                "member",
                "申请人",
                "ENABLED",
                1,
                3L,
                "approver",
                "审批人",
                "ENABLED",
                1,
                source,
                "来源" + source,
                "ENDED",
                now.minusDays(1),
                now.minusDays(1),
                now,
                "结束",
                null);
    }

    /**
     * 停用既要关闭有效授权也要结束待补充项，任务重复投递不再追加修订。
     */
    @Test
    void terminatesOpenItemsOnlyOnceWhenAccountIsDisabled() {
        request.setJoint(false);
        second.setState("NEEDS_SUPPLEMENT");
        when(requests.selectList(any())).thenReturn(List.of(request));
        when(grants.selectList(any())).thenReturn(List.of(one)).thenReturn(List.of());

        scope.terminateForUser(2L, 8L, "账号停用");
        scope.terminateForUser(2L, 8L, "账号停用");

        assertThat(first.getState()).isEqualTo("ENDED");
        assertThat(second.getState()).isEqualTo("ENDED");
        assertThat(one.getEndedBy()).isEqualTo(8L);
        assertThat(request.getVersion()).isEqualTo(5);
        verify(reads).revision(eq(7L), eq(5), eq("ACCOUNT_DISABLED"), eq(8L), anyString());
        verify(grants).updateById(one);
    }

    /**
     * 规则失效时不得把授权降级为不受限的来源。
     */
    @Test
    void failsClosedWhenRulesDisappear() {
        when(rules.selectByIds(List.of(5L))).thenReturn(List.of());
        assertThatThrownBy(() -> scope.current(2L)).hasMessageContaining("规则已不可用");
        assertThatThrownBy(() -> scope.previewRevoke(21L, 3, "旧版本")).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(audits, reviews);
    }
}
