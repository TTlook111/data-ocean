package com.dataocean.module.iam.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.iam.entity.dto.ActionReasonDTO;
import com.dataocean.module.iam.entity.dto.UserImpactPreviewDTO;
import com.dataocean.module.iam.entity.dto.VersionActionDTO;
import com.dataocean.module.iam.entity.po.UserPO;
import com.dataocean.module.iam.entity.vo.ImpactPreviewVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.mapper.GuardMapper;
import com.dataocean.module.iam.mapper.UserMapper;
import com.dataocean.module.iam.security.IamRequestPermission;
import com.dataocean.module.iam.service.IamViewAssembler;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ReviewService;

import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 管理员可停用其他人员，但不能对本人发起预览或提交。
 */
@ExtendWith(MockitoExtension.class)
class UserDisableTest {

    /**
     * 预览所需的授权读锁。
     */
    @Mock
    private GuardMapper guard;

    /**
     * 当前人员操作的预览权限。
     */
    @Mock
    private IamRequestPermission requestPermission;

    /**
     * 受保护目标的管理权限。
     */
    @Mock
    private PermissionService permissions;

    /**
     * 当前人员记录的权威读取入口。
     */
    @Mock
    private IamViewAssembler views;

    /**
     * 在测试内执行真实写入回调。
     */
    @Mock
    private MutationService mutations;

    /**
     * 被拒绝的操作不能签发或使用核对凭据。
     */
    @Mock
    private ReviewService reviews;

    /**
     * 被拒绝的操作不能修改人员状态。
     */
    @Mock
    private UserMapper users;

    /**
     * 停用目标的访问来源终止入口。
     */
    @Mock
    private AccessScopeService accessScopes;

    /**
     * 记录实际停用目标与操作原因。
     */
    @Mock
    private AuditService audits;

    /**
     * 人员预览和正式停用共用的业务服务。
     */
    @InjectMocks
    private UserServiceImpl service;

    /**
     * 登录主体固定，按场景准备本人或另一名同名人员。
     */
    private UserPO prepareTarget(long id) {
        SecurityContextHolder.getContext()
                .setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        new IamPrincipal(1234, 1, "admin", "管理员"), null, List.of()));
        var user = new UserPO();
        user.setId(id);
        user.setDisplayName("管理员");
        user.setVersion(1);
        user.setLifecycle("ENABLED");
        when(views.user(id)).thenReturn(user);
        return user;
    }

    /**
     * 让两种提交走相同的命令入口，隔离事务和防重存储。
     */
    private void executeCommand(String target, VersionActionDTO input) {
        when(mutations.execute(
                        eq("users.disable"), eq("command"), eq(target), eq(input), eq(1), eq(true), eq(false), any()))
                .thenAnswer(invocation -> {
                    // 只替代命令事务边界，保留人员服务内部的停用校验。
                    Supplier<MutationVO> action = invocation.getArgument(7);
                    return action.get();
                });
    }

    /**
     * 清理线程身份，避免影响下一次验证。
     */
    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 核对后正常停用同名的其他人员，写入、权限终止与审计必须指向同一目标。
     */
    @Test
    void disablesAnotherUserAfterPreview() {
        var target = prepareTarget(5678L);
        var reason = new ActionReasonDTO("人员离职");
        var preview = new ImpactPreviewVO();
        preview.setReviewToken("other-review");
        when(reviews.preview(eq("DISABLE"), eq("5678"), eq(1), eq(reason), any(), any(), any()))
                .thenReturn(preview);

        var reviewed = service.preview("5678", new UserImpactPreviewDTO("DISABLE", 1, reason));
        verifyNoInteractions(users, accessScopes, audits);

        var input = new VersionActionDTO(1, reviewed.getReviewToken(), reason.getReason());
        executeCommand("5678", input);
        when(users.lifecycle(5678L, "DISABLED", "人员离职", null)).thenAnswer(invocation -> {
            // 模拟状态更新后回读到的新版本，保留真实业务回执组装。
            target.setLifecycle("DISABLED");
            target.setVersion(2);
            return 1;
        });

        var result = service.disable("5678", input, "command");

        verify(reviews).verify("DISABLE", "5678", 1, input, "other-review");
        verify(users).lifecycle(5678L, "DISABLED", "人员离职", null);
        verify(accessScopes).terminateForUser(5678L, 1234L, "人员离职");
        verify(mutations).invalidateAuthentication(5678L, "USER_DISABLED");
        verify(audits)
                .record(argThat(entry -> "users.disable".equals(entry.getActionCode())
                        && "5678".equals(entry.getTargetId())
                        && "人员离职".equals(entry.getReason())
                        && "command".equals(entry.getCommandId())));
        assertThat(result.getTargetId()).isEqualTo("5678");
        assertThat(result.getVersion()).isEqualTo(2);
    }

    /**
     * 直接请求预览时拒绝为自己生成停用提案。
     */
    @Test
    void deniesOwnPreview() {
        prepareTarget(1234L);
        var input = new UserImpactPreviewDTO("DISABLE", 1, new ActionReasonDTO("停用测试"));
        assertThatThrownBy(() -> service.preview("1234", input))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("不能停用自己的账号");
        verifyNoInteractions(reviews, users);
    }

    /**
     * 绕过页面直接提交也必须在使用凭据和变更状态前拒绝。
     */
    @Test
    void deniesOwnSubmission() {
        prepareTarget(1234L);
        var input = new VersionActionDTO(1, "test-review", "停用测试");
        executeCommand("1234", input);
        assertThatThrownBy(() -> service.disable("1234", input, "command"))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("不能停用自己的账号");
        verifyNoInteractions(reviews, users);
    }
}
