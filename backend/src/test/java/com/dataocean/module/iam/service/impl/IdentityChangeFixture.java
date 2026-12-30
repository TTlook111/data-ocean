package com.dataocean.module.iam.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.iam.entity.po.UserPO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.mapper.DepartmentMapper;
import com.dataocean.module.iam.mapper.MembershipMapper;
import com.dataocean.module.iam.mapper.RoleAssignmentMapper;
import com.dataocean.module.iam.mapper.RoleMapper;
import com.dataocean.module.iam.mapper.UserMapper;
import com.dataocean.module.iam.service.IamViewAssembler;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ReviewService;

import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 角色历史恢复和账号生命周期共享的身份、分配及审计边界。
 */
abstract class IdentityChangeFixture {
    /**
     * 账号状态。
     */
    final UserMapper users = mock(UserMapper.class);

    /**
     * 主部门可用性。
     */
    final DepartmentMapper departments = mock(DepartmentMapper.class);

    /**
     * 在任成员关系。
     */
    final MembershipMapper memberships = mock(MembershipMapper.class);

    /**
     * 当前角色和历史修订。
     */
    final RoleMapper roles = mock(RoleMapper.class);

    /**
     * 人员实际角色。
     */
    final RoleAssignmentMapper assignments = mock(RoleAssignmentMapper.class);

    /**
     * 授予上限与受保护资格。
     */
    final PermissionService permissions = mock(PermissionService.class);

    /**
     * 当前目标快照。
     */
    final IamViewAssembler views = mock(IamViewAssembler.class);

    /**
     * 执行同一事务内的业务回调。
     */
    final MutationService mutations = mock(MutationService.class);

    /**
     * 审批核对依据。
     */
    final ReviewService reviews = mock(ReviewService.class);

    /**
     * 角色可恢复快照与变更记录。
     */
    final AuditService audits = mock(AuditService.class);

    /**
     * 历史集合还原。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 使用正式成员及角色校验。
     */
    final AssignmentServiceImpl changes =
            new AssignmentServiceImpl(memberships, departments, roles, assignments, permissions);

    /**
     * 待处理的其他账号。
     */
    final UserPO target = new UserPO();

    /**
     * 变更命令。
     */
    final String command = "e40d337e-02f1-4cd6-a6aa-21f7e3b35512";
    /**
     * 以指定平台用户执行，方法结束后清理线程上下文。
     */
    void login(long id) {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        new IamPrincipal(id, 1L, "user" + id, "办理人"), null, List.of()));
    }

    /**
     * 避免身份泄漏到其他用例。
     */
    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }
    /**
     * 在账号状态变更前读取修订，授权命令本身的核验单独覆盖。
     */
    @BeforeEach
    void prepareTarget() {
        login(7L);
        when(mutations.execute(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any()))
                .thenAnswer(call -> call.<Supplier<MutationVO>>getArgument(7).get());
        target.setId(9L);
        target.setLifecycle("ENABLED");
        target.setVersion(4);
        when(views.user(9L)).thenReturn(target);
    }
}
