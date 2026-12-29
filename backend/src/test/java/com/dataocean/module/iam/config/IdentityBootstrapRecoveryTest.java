package com.dataocean.module.iam.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.DataOceanProperties;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.iam.entity.po.GuardPO;
import com.dataocean.module.iam.entity.po.PermissionPO;
import com.dataocean.module.iam.entity.po.UserPO;
import com.dataocean.module.iam.mapper.CredentialMapper;
import com.dataocean.module.iam.mapper.DepartmentMapper;
import com.dataocean.module.iam.mapper.GuardMapper;
import com.dataocean.module.iam.mapper.MembershipMapper;
import com.dataocean.module.iam.mapper.PermissionMapper;
import com.dataocean.module.iam.mapper.RoleAssignmentMapper;
import com.dataocean.module.iam.mapper.RoleMapper;
import com.dataocean.module.iam.mapper.UserMapper;
import com.dataocean.module.iam.service.PermissionService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * 核对空库首管理员、未完成初始化的恢复和并发启动时的写入边界。
 */
class IdentityBootstrapRecoveryTest {
    /**
     * 受控的合成初始化配置。
     */
    private final DataOceanProperties properties = new DataOceanProperties();

    /**
     * 全局锁和初始化标志。
     */
    private final GuardMapper guard = mock(GuardMapper.class);

    /**
     * 已存在或待补齐的管理员。
     */
    private final UserMapper users = mock(UserMapper.class);

    /**
     * 不可重复创建的首份凭据。
     */
    private final CredentialMapper credentials = mock(CredentialMapper.class);

    /**
     * 根部门。
     */
    private final DepartmentMapper departments = mock(DepartmentMapper.class);

    /**
     * 主成员关系。
     */
    private final MembershipMapper members = mock(MembershipMapper.class);

    /**
     * 实际种子生成的权限清单。
     */
    private final PermissionMapper catalog = mock(PermissionMapper.class);

    /**
     * 完整恢复资格。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 初始角色和授予上限。
     */
    private final RoleMapper roles = mock(RoleMapper.class);

    /**
     * 首管理员的角色分配。
     */
    private final RoleAssignmentMapper assignments = mock(RoleAssignmentMapper.class);

    /**
     * 初始化记录。
     */
    private final AuditService audits = mock(AuditService.class);

    /**
     * 隔离存储散列。
     */
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);

    /**
     * 从内存读取合成配置。
     */
    private final ResourceLoader loader = mock(ResourceLoader.class);

    /**
     * 核对失败传播和事务回滚。
     */
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);

    /**
     * 当前锁内的初始状态。
     */
    private final GuardPO state = new GuardPO();

    /**
     * 真实启动流程和种子反序列化。
     */
    private final IdentityBootstrap bootstrap = new IdentityBootstrap(
            properties,
            guard,
            users,
            credentials,
            departments,
            members,
            catalog,
            permissions,
            roles,
            assignments,
            audits,
            encoder,
            new JsonCodec(JsonMapper.builder().build()),
            loader,
            new TransactionTemplate(manager));
    /**
     * 账号和部门由本轮显式提供，内存资源不读取项目私有配置。
     */
    @BeforeEach
    void prepare() {
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(guard.selectById(1)).thenReturn(state);
        when(guard.lock()).thenReturn(state);
        properties.setBootstrapUsername("operator");
        properties.setBootstrapDisplayName("初始化人员");
        properties.setBootstrapDepartmentCode("ROOT");
        properties.setBootstrapDepartmentName("组织");
        properties.setBootstrapPasswordFile("classpath:synthetic");
    }

    /**
     * 在锁内发现另一进程先完成时不得重建任何权限或账号。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void seedsCompleteRecoveryOnlyOnWinningStartup(boolean lost) throws IOException {
        var resource = new ByteArrayResource("LocalFixture12".getBytes(StandardCharsets.UTF_8));
        when(loader.getResource("classpath:synthetic")).thenReturn(resource);
        when(encoder.encode(anyString())).thenReturn("encoded");
        when(users.create(any(), isNull(), eq(false))).thenReturn(71L);
        when(departments.create(any(), isNull(), isNull(), eq(71L))).thenReturn(81L);
        List<PermissionPO> granted = new ArrayList<>();
        when(catalog.insert(any(PermissionPO.class))).thenAnswer(call -> {
            // 当前权限行决定可授予集合，不用预设权限数。
            granted.add(call.getArgument(0));
            return 1;
        });
        when(catalog.all()).thenReturn(granted);
        when(roles.create(any(), anyString(), anyString(), eq(true), eq(71L))).thenReturn(11L, 12L, 13L);
        if (lost) {
            var completed = new GuardPO();
            completed.setBootstrapCompleted(true);
            when(guard.lock()).thenReturn(completed);
        }

        bootstrap.run(null);

        if (lost) {
            verifyNoInteractions(credentials, departments, roles, assignments, audits);
            verify(guard, never()).completeBootstrap();
            return;
        }
        verify(credentials).create(71L, "encoded");
        verify(members).add(71L, 81L, true, 71L);
        verify(assignments).assign(71L, 11L, 1, 71L);
        assertThat(granted)
                .extracting(PermissionPO::getCode)
                .doesNotHaveDuplicates()
                .contains("users.recover", "roles.protected");
        verify(roles).addGrant(11L, "users.recover", 71L);
        verify(roles, never()).addGrant(12L, "users.recover", 71L);
        verify(roles, never()).addGrant(12L, "roles.protected", 71L);
        var order = inOrder(guard, permissions, audits, manager);
        order.verify(guard).completeBootstrap();
        order.verify(permissions).ensureRecovery();
        order.verify(audits).bootstrap(argThat(row -> "71".equals(row.getTargetId())));
        order.verify(manager).commit(any());
    }

    /**
     * 只补齐待恢复的原管理员，不重新设置密码；恢复保护失败时整笔回滚。
     */
    @ParameterizedTest
    @ValueSource(strings = {"完成", "普通用户", "已恢复", "恢复受阻"})
    void resumesOnlyRecordedBootstrapUser(String mode) throws IOException {
        when(users.exists(null)).thenReturn(true);
        var admin = new UserPO();
        admin.setId(71L);
        when(users.pendingBootstrapAdmin()).thenReturn("普通用户".equals(mode) ? null : admin);
        state.setBootstrapCompleted("已恢复".equals(mode));
        if ("恢复受阻".equals(mode)) {
            doThrow(BizIllegalException.state("没有恢复人员")).when(permissions).ensureRecovery();
            assertThatThrownBy(() -> bootstrap.run(null)).hasMessageContaining("没有恢复人员");
            verify(manager).rollback(any());
            verifyNoInteractions(audits);
        } else {
            bootstrap.run(null);
            if ("完成".equals(mode)) {
                verify(users).invalidate(71L, false);
                verify(guard).completeBootstrap();
                verify(audits).bootstrap(argThat(row -> "71".equals(row.getTargetId())));
            } else {
                verify(users, never()).invalidate(anyLong(), anyBoolean());
                verify(guard, never()).completeBootstrap();
                verifyNoInteractions(audits);
            }
        }
        verifyNoInteractions(credentials, loader, encoder, assignments);
    }
}
