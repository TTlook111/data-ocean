package com.dataocean.module.iam.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.DataOceanProperties;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.iam.entity.dto.InitialPasswordDTO;
import com.dataocean.module.iam.entity.dto.LoginDTO;
import com.dataocean.module.iam.entity.po.CredentialPO;
import com.dataocean.module.iam.entity.po.GuardPO;
import com.dataocean.module.iam.entity.po.UserPO;
import com.dataocean.module.iam.mapper.CredentialMapper;
import com.dataocean.module.iam.mapper.GuardMapper;
import com.dataocean.module.iam.mapper.UserMapper;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 验证凭据初检到加锁复核之间的变化及改密事务失败。
 */
class AuthStateTransitionTest {
    /**
     * 账号行锁。
     */
    private final UserMapper users = mock(UserMapper.class);

    /**
     * 凭据修订。
     */
    private final CredentialMapper credentials = mock(CredentialMapper.class);

    /**
     * 初始化和安全版本。
     */
    private final GuardMapper guard = mock(GuardMapper.class);

    /**
     * 使用合成登录结果。
     */
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);

    /**
     * 登录限流。
     */
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    /**
     * 隔离本机密钥。
     */
    private final SecretKeyProvider keys = mock(SecretKeyProvider.class);

    /**
     * 正常登录能力和恢复条件。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 改密记录。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 旧身份失效通知。
     */
    private final MutationService mutations = mock(MutationService.class);

    /**
     * 观察复核失败后的事务回滚。
     */
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);

    /**
     * 正式认证和改密服务。
     */
    private final AuthServiceImpl service = new AuthServiceImpl(
            users,
            credentials,
            guard,
            encoder,
            redis,
            new DataOceanProperties(),
            keys,
            new TransactionTemplate(manager),
            permissions,
            audit,
            mutations);

    /**
     * 账号初检结果。
     */
    private final UserPO user = new UserPO();

    /**
     * 初次读取的凭据。
     */
    private final CredentialPO original = new CredentialPO();

    /**
     * 合成登录输入。
     */
    private final LoginDTO input = new LoginDTO();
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
     * 只替换限流、存储和密码编码边界，事务使用真实模板。
     */
    @BeforeEach
    void setUp() {
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        user.setId(7L);
        user.setLifecycle("ENABLED");
        user.setAuthenticationVersion(1L);
        user.setVersion(4);
        original.setCredentialRevision(3);
        original.setPasswordHash("stored");
        input.setUsername("member");
        input.setPassword("synthetic");
        when(keys.hmac(anyString())).thenReturn(new byte[] {1});
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyString()))
                .thenReturn(1L);
        when(encoder.matches("synthetic", "stored")).thenReturn(true);
        when(users.byUsername("member")).thenReturn(user);
        when(users.lock(7L)).thenReturn(user);
        when(users.selectById(7L)).thenReturn(user);
        when(credentials.selectById(7L)).thenReturn(original);
        when(guard.selectById(1)).thenReturn(new GuardPO());
    }

    /**
     * 初检后账号或凭据被变更、撤走，或首登未能登记，都不能创建新会话。
     */
    @ParameterizedTest
    @ValueSource(strings = {"停用", "版本变化", "凭据变更", "人员缺失", "凭据缺失", "首登登记失败"})
    void rejectsChangesWhileAuthenticating(String fault) {
        var locked = new UserPO();
        locked.setId(7L);
        locked.setLifecycle("ENABLED");
        locked.setAuthenticationVersion(1L);
        when(users.lock(7L)).thenReturn(locked);
        switch (fault) {
            case "停用" -> locked.setLifecycle("DISABLED");
            case "版本变化" -> locked.setAuthenticationVersion(2L);
            case "凭据变更" -> when(credentials.selectById(7L)).thenReturn(original, new CredentialPO());
            case "人员缺失" -> when(users.lock(7L)).thenReturn(null);
            case "凭据缺失" -> when(credentials.selectById(7L)).thenReturn(original, null);
            case "首登登记失败" -> when(users.firstLogin(7L, 1L)).thenReturn(0);
            default -> throw new AssertionError(fault);
        }
        assertThatThrownBy(() -> service.authenticate(input, "local"))
                .isInstanceOf(BizIllegalException.class)
                .hasMessage("登录名或密码不正确");
        verify(manager).rollback(any());
    }

    /**
     * 强制改密期间不可下发功能列表，认证版本改变后旧登录立即失效。
     */
    @Test
    void restrictsInitialSessionUntilPasswordChange() {
        user.setMustChangePassword(true);
        when(users.firstLogin(7L, 1L)).thenReturn(1);
        var principal = service.authenticate(input, "local");
        var current = service.current(principal, 100L);
        assertThat(current.getAuthenticationState()).isEqualTo("PASSWORD_CHANGE_REQUIRED");
        assertThat(current.getPermissionCodes()).isEmpty();
        verifyNoInteractions(permissions);

        user.setAuthenticationVersion(2L);
        assertThatThrownBy(() -> service.current(principal, 100L)).hasMessageContaining("登录已失效");
    }

    /**
     * 改密在初检或锁后发现原身份已不存在时，都不能写入新凭据。
     */
    @ParameterizedTest
    @ValueSource(strings = {"初检缺失", "锁后缺失", "账号缺失"})
    void stopsPasswordChangeIfIdentityDisappears(String failure) {
        login(7L);
        user.setMustChangePassword(true);
        switch (failure) {
            case "初检缺失" -> when(credentials.selectById(7L)).thenReturn(null);
            case "锁后缺失" -> when(credentials.selectById(7L)).thenReturn(original, null);
            case "账号缺失" -> when(users.lock(7L)).thenReturn(null);
            default -> throw new AssertionError(failure);
        }
        assertThatThrownBy(() -> service.initialPassword(passwordChange()))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("登录已失效");
        verify(credentials, never()).password(anyLong(), any());
        verifyNoInteractions(audit, mutations);
    }

    /**
     * 使用合成凭据触发正式的强度与一致性核对。
     */
    private InitialPasswordDTO passwordChange() {
        var data = new InitialPasswordDTO();
        data.setExpectedVersion(4);
        data.setNewPassword("SyntheticOnly1");
        data.setConfirmPassword(data.getNewPassword());
        return data;
    }

    /**
     * 改密后失去最后恢复途径必须回滚，不能派发失效事件或记录成功。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changesPasswordOnlyWithRecoveryPath(boolean available) {
        login(7L);
        user.setMustChangePassword(true);
        var data = passwordChange();
        when(encoder.encode(data.getNewPassword())).thenReturn("updated");
        if (!available) {
            doThrow(BizIllegalException.state("无法恢复")).when(permissions).ensureRecovery();
            assertThatThrownBy(() -> service.initialPassword(data)).hasMessageContaining("无法恢复");
            verify(manager).rollback(any());
            verifyNoInteractions(audit, mutations);
            return;
        }

        service.initialPassword(data);
        verify(credentials).password(7L, "updated");
        verify(users).invalidate(7L, false);
        verify(mutations).invalidateAuthentication(7L, "PASSWORD_CHANGED");
        verify(audit).record(argThat(row -> "auth.password.initial".equals(row.getActionCode())));
        verify(manager).commit(any());
    }
}
