package com.dataocean.module.iam.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.iam.entity.dto.RecoverUserDTO;
import com.dataocean.module.iam.entity.po.RoleAssignmentPO;
import com.dataocean.module.iam.entity.po.RolePO;
import com.dataocean.module.iam.entity.po.RoleSnapshotPO;
import com.dataocean.module.iam.entity.vo.ImpactPreviewVO;
import com.dataocean.module.iam.entity.vo.RoleVersionRefVO;
import com.dataocean.module.iam.mapper.GuardMapper;
import com.dataocean.module.iam.mapper.PermissionMapper;
import com.dataocean.module.iam.security.RoleProfilePermission;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 管理恢复仅允许经核对、可授予且当前状态仍相容的角色。
 */
class RoleRecoveryTest extends IdentityChangeFixture {
    /**
     * 历史核对和恢复入口。
     */
    private final RoleServiceImpl service = new RoleServiceImpl(
            roles,
            assignments,
            users,
            mock(GuardMapper.class),
            mock(PermissionMapper.class),
            permissions,
            mock(RoleProfilePermission.class),
            views,
            changes,
            mutations,
            reviews,
            audits,
            json);

    /**
     * 可恢复的共享角色。
     */
    private final RolePO role = new RolePO();

    /**
     * 仅指定既有审计记录。
     */
    private final RecoverUserDTO request = new RecoverUserDTO();
    /**
     * 当前版本不同但权限组成一致，旧审计并非直接写回的角色版本。
     */
    @BeforeEach
    void prepareHistory() {
        request.setExpectedVersion(4);
        request.setReason("恢复管理分配");
        request.setReviewToken("token");
        request.setSourceAuditId("80");
        role.setId(20L);
        role.setVersion(6);
        role.setLifecycle("ENABLED");
        var snapshot = new RoleSnapshotPO();
        snapshot.setPermissionCodes(json.write(List.of("users.recover", "users.view")));
        snapshot.setGrantablePermissionCodes(json.write(List.of("users.view")));
        when(roles.snapshot(20L, 2)).thenReturn(snapshot);
        when(roles.permissions(20L)).thenReturn(List.of("users.view", "users.recover"));
        when(roles.grantable(20L)).thenReturn(List.of("users.view"));
        when(roles.selectById(20L)).thenReturn(role);
        when(views.role(20L)).thenReturn(role);
        when(audits.recoveryRoles(9L, 80L)).thenReturn(List.of(new RoleVersionRefVO("20", 2)));
        when(reviews.preview(eq("RECOVER"), eq("9"), eq(4), any(), any(), any(), any()))
                .thenReturn(new ImpactPreviewVO());
    }

    /**
     * 有效历史允许恢复当前等价版本，并核对使用权和授予权。
     */
    @Test
    void restoresCompatibleRoleAndAuditsCurrentVersion() {
        var preview = service.previewRecovery("9", request);
        assertThat(preview.getRestoredRoles()).containsExactly(new RoleVersionRefVO("20", 6));
        service.recover("9", request, command);

        verify(permissions, times(2)).checkGrant(eq(List.of("users.view", "users.recover")), eq("users.recover"));
        verify(assignments).assign(9L, 20L, 6, 7L);
        verify(users).touch(9L);
        verify(audits).record(argThat(row -> row.getAfterRoles().equals(preview.getRestoredRoles())));
    }

    /**
     * 预览后共享角色或账号变化时重新核对，不回写旧的共享配置。
     */
    @ParameterizedTest
    @ValueSource(strings = {"停用人员", "人员修订", "角色停用", "丢失快照", "使用权变化", "授予权变化", "超出上限"})
    void rejectsChangedHistoryBeforeWriting(String reason) {
        service.previewRecovery("9", request);
        switch (reason) {
            case "停用人员" -> target.setLifecycle("DISABLED");
            case "人员修订" -> target.setVersion(5);
            case "角色停用" -> role.setLifecycle("DISABLED");
            case "丢失快照" -> when(roles.snapshot(20L, 2)).thenReturn(null);
            case "使用权变化" -> when(roles.permissions(20L)).thenReturn(List.of("users.view"));
            case "授予权变化" -> when(roles.grantable(20L)).thenReturn(List.of("users.view", "users.recover"));
            case "超出上限" -> doThrow(BizIllegalException.denied())
                    .when(permissions)
                    .checkGrant(any(), eq("users.recover"));
            default -> throw new AssertionError(reason);
        }
        assertThatThrownBy(() -> service.recover("9", request, command)).isInstanceOf(BizIllegalException.class);
        verify(assignments, never()).assign(anyLong(), anyLong(), anyInt(), anyLong());
        verify(audits, never()).record(any());
        verifyNoInteractions(users);
    }

    /**
     * 已存在的分配按原样保留，重复恢复不增加修订或重复写审计。
     */
    @Test
    void leavesExistingAssignmentUnchanged() {
        var assigned = new RoleAssignmentPO();
        assigned.setRoleId(20L);
        when(assignments.assignments(9L)).thenReturn(List.of(assigned));
        when(views.roleVersions(9L)).thenReturn(List.of(new RoleVersionRefVO("20", 6)));

        assertThat(service.recover("9", request, command).getVersion()).isEqualTo(4);
        verify(assignments, never()).assign(anyLong(), anyLong(), anyInt(), anyLong());
        verify(audits, never()).record(any());
        verifyNoInteractions(users);
    }
}
