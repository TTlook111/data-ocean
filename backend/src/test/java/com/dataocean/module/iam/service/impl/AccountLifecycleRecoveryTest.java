package com.dataocean.module.iam.service.impl;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.iam.entity.dto.EnableUserDTO;
import com.dataocean.module.iam.entity.dto.MembershipSelectionDTO;
import com.dataocean.module.iam.entity.dto.VersionActionDTO;
import com.dataocean.module.iam.entity.po.DepartmentPO;
import com.dataocean.module.iam.mapper.CredentialMapper;
import com.dataocean.module.iam.mapper.GuardMapper;
import com.dataocean.module.iam.security.IamRequestPermission;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 停用、恢复和归档均重新核对最新授权，避免重建已经结束的个人访问。
 */
class AccountLifecycleRecoveryTest extends IdentityChangeFixture {
    /**
     * 个人访问来源。
     */
    private final AccessScopeService access = mock(AccessScopeService.class);

    /**
     * 账号状态变更。
     */
    private final UserServiceImpl service = new UserServiceImpl(
            users,
            mock(CredentialMapper.class),
            departments,
            memberships,
            roles,
            assignments,
            mock(GuardMapper.class),
            views,
            permissions,
            mock(IamRequestPermission.class),
            changes,
            mutations,
            access,
            reviews,
            audits,
            mock(PasswordEncoder.class),
            json);

    /**
     * 恢复前复核。
     */
    private final EnableUserDTO input = new EnableUserDTO();

    /**
     * 停用和归档依据。
     */
    private final VersionActionDTO action = new VersionActionDTO();

    /**
     * 拟恢复的主部门。
     */
    private final DepartmentPO primary = new DepartmentPO();
    /**
     * 恢复时选择新主部门，保留独立的复核依据。
     */
    @BeforeEach
    void prepare() {
        var membership = new MembershipSelectionDTO();
        membership.setPrimaryDepartmentId("12");
        membership.setSecondaryDepartmentIds(List.of());
        primary.setLifecycle("ENABLED");
        when(departments.selectById(12L)).thenReturn(primary);
        input.setMembership(membership);
        input.setRoles(List.of());
        input.setReviewedAccess(true);
        input.setExpectedVersion(4);
        input.setReviewToken("token");
        input.setReason("人员恢复");
        action.setExpectedVersion(4);
        action.setReason("人员离开");
        action.setReviewToken("token");
    }

    /**
     * 先终止个人来源再通知旧登录失效，不能等待事件来撤销数据访问。
     */
    @Test
    void terminatesAccessBeforeInvalidatingSessions() {
        service.disable("9", action, command);
        var order = inOrder(users, access, mutations, audits);
        order.verify(users).lifecycle(9L, "DISABLED", "人员离开", null);
        order.verify(access).terminateForUser(9L, 7L, "人员离开");
        order.verify(mutations).invalidateAuthentication(9L, "USER_DISABLED");
        order.verify(audits).record(any());
    }

    /**
     * 恢复时变更部门必须追加调岗权限，旧的来源不得自动恢复。
     */
    @Test
    void enablesWithReviewedMembershipOnly() {
        target.setLifecycle("DISABLED");
        service.enable("9", input, command);
        verify(permissions).require("users.transfer");
        verify(memberships).add(9L, 12L, true, 7L);
        verify(users).lifecycle(9L, "ENABLED", "人员恢复", null);
        verify(mutations).invalidateAuthentication(9L, "USER_ENABLED");
        verifyNoInteractions(access);
    }

    /**
     * 状态、归属、复核或调岗授权失效时不得部分启用。
     */
    @ParameterizedTest
    @ValueSource(strings = {"归档", "未复核", "部门停用", "调岗失权", "重复归属", "受保护"})
    void blocksInvalidEnablement(String failure) {
        target.setLifecycle("DISABLED");
        switch (failure) {
            case "归档" -> target.setLifecycle("ARCHIVED");
            case "未复核" -> input.setReviewedAccess(false);
            case "部门停用" -> primary.setLifecycle("DISABLED");
            case "调岗失权" -> doThrow(BizIllegalException.denied())
                    .when(permissions)
                    .require("users.transfer");
            case "重复归属" -> input.getMembership().setSecondaryDepartmentIds(List.of("12"));
            case "受保护" -> {
                when(permissions.protectedUser(9L)).thenReturn(true);
                doThrow(BizIllegalException.denied()).when(permissions).require("roles.protected");
            }
            default -> throw new AssertionError(failure);
        }
        assertThatThrownBy(() -> service.enable("9", input, command)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(users, access, audits);
        verify(memberships, never()).add(anyLong(), anyLong(), anyBoolean(), anyLong());
    }

    /**
     * 仍负责部门时禁止归档，解除关联后才结束角色和成员关系。
     */
    @Test
    void archivesOnlyAfterDepartmentHandoff() {
        target.setLifecycle("DISABLED");
        when(departments.hasManagedDepartment(9L)).thenReturn(true, false);
        assertThatThrownBy(() -> service.archive("9", action, command)).hasMessageContaining("部门负责人");
        verifyNoInteractions(memberships, assignments, access, users);
        service.archive("9", action, command);
        verify(memberships).endUser(9L, 7L);
        verify(assignments).endUser(9L, 7L);
        verify(access).terminateForUser(9L, 7L, "人员离开");
        verify(mutations).invalidateAuthentication(9L, "USER_ARCHIVED");
    }
}
