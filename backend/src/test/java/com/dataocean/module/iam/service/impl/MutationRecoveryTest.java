package com.dataocean.module.iam.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.infrastructure.persistence.CommandMapper;
import com.dataocean.infrastructure.persistence.CommandPO;
import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.iam.entity.po.GuardPO;
import com.dataocean.module.iam.entity.po.UserPO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.mapper.GuardMapper;
import com.dataocean.module.iam.mapper.UserMapper;
import com.dataocean.module.iam.service.PermissionService;

import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 验证授权命令的重放、认证版本变化和一致性保护。
 */
class MutationRecoveryTest {
    /**
     * 全局授权版本。
     */
    private final GuardMapper guard = mock(GuardMapper.class);

    /**
     * 当前身份与账号锁。
     */
    private final UserMapper users = mock(UserMapper.class);

    /**
     * 幂等命令记录。
     */
    private final CommandMapper commands = mock(CommandMapper.class);

    /**
     * 权限失效事件。
     */
    private final OutboxMapper events = mock(OutboxMapper.class);

    /**
     * 动作权限和可恢复条件。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 提交前审计核实。
     */
    private final AuditService audits = mock(AuditService.class);

    /**
     * 载荷摘要服务。
     */
    private final Fingerprints fingerprints = mock(Fingerprints.class);

    /**
     * 既有摘要验证服务。
     */
    private final SecretKeyProvider keys = mock(SecretKeyProvider.class);

    /**
     * 按实际格式保存命令回执。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 授权事务入口。
     */
    private final MutationServiceImpl service =
            new MutationServiceImpl(guard, users, commands, events, permissions, audits, json, fingerprints, keys);

    /**
     * 当前账号。
     */
    private final UserPO actor = new UserPO();

    /**
     * 同一重放编号。
     */
    private final String command = "e40d337e-02f1-4cd6-a6aa-21f7e3b35512";

    /**
     * 账号恢复操作。
     */
    private final String operation = "users.enable";
    /**
     * 单次执行业务动作，重放时不得触发。
     */
    private final Supplier<MutationVO> change = mock();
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
     * 固定账号、版本和当前操作的指纹，避免依赖本机密钥。
     */
    @BeforeEach
    void prepare() {
        login(7L);
        actor.setId(7L);
        actor.setLifecycle("ENABLED");
        actor.setAuthenticationVersion(1);
        when(users.selectById(7L)).thenReturn(actor);
        when(fingerprints.command(operation, "9", "payload")).thenReturn(new byte[] {1});
        when(change.get()).thenReturn(new MutationVO(null, "user", "9", 5));
        var current = new GuardPO();
        current.setSecurityVersion(11L);
        when(guard.selectById(1)).thenReturn(current);
    }

    /**
     * 按同一目标和输入提交原命令。
     */
    private MutationVO execute() {
        return service.execute(operation, command, "9", "payload", 4, true, false, change);
    }

    /**
     * 成功后回包丢失时只返回原结果，不重复授予、派发或审计。
     */
    @Test
    void replaysCommittedResultWithOriginalTarget() {
        var result = execute();
        var order = inOrder(commands, change, permissions, guard, events, audits);
        order.verify(commands).insert(eq(7L), eq(operation), eq(command), any());
        order.verify(change).get();
        order.verify(permissions).ensureRecovery();
        order.verify(guard).increment();
        order.verify(events)
                .append(argThat(event -> "iam.authorization.changed".equals(event.getEventType())
                        && command.equals(event.getCommandId())));
        order.verify(audits).assertRecorded(7L, command, operation, "9");
        order.verify(commands).complete(7L, operation, command, json.write(result));
        var row = new CommandPO();
        row.setCommandId(command);
        row.setOperationCode(operation);
        row.setState("COMMITTED");
        row.setResultRef(json.write(result));
        row.setPayloadHmac(new byte[] {1});
        when(commands.find("7", operation, command)).thenReturn(row);
        when(keys.matches(any(byte[].class), any(byte[].class))).thenReturn(true);

        assertThat(execute()).isEqualTo(result);
        assertThat(service.status(command, operation).getTarget().getVersion()).isEqualTo(5);
        verify(change).get();
        verify(events).append(any());
    }

    /**
     * 仍在办理和同号异内容均不允许重放业务动作。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsConflictingOrUnfinishedCommand(boolean sameContent) {
        var row = new CommandPO();
        row.setState("ACCEPTED");
        row.setPayloadHmac(new byte[] {1});
        when(commands.find("7", operation, command)).thenReturn(row);
        when(keys.matches(any(byte[].class), any(byte[].class))).thenReturn(sameContent);
        assertThatThrownBy(this::execute)
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining(sameContent ? "仍在处理" : "内容不同");
        verifyNoInteractions(change, events, audits);
    }

    /**
     * 登录被撤销或进入强制改密后，命令回执也不能跳过身份复核。
     */
    @ParameterizedTest
    @ValueSource(strings = {"disabled", "revision", "password"})
    void authenticatesBeforeReadingReceipt(String reason) {
        switch (reason) {
            case "disabled" -> actor.setLifecycle("DISABLED");
            case "revision" -> actor.setAuthenticationVersion(2L);
            case "password" -> actor.setMustChangePassword(true);
            default -> throw new AssertionError(reason);
        }
        assertThatThrownBy(this::execute).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(commands, change, audits, events);
    }

    /**
     * 任一必要写入或恢复保护失败都必须向事务传播，禁止标记命令成功。
     */
    @ParameterizedTest
    @ValueSource(strings = {"recovery", "event", "audit"})
    void propagatesFailureBeforeCompletingCommand(String reason) {
        var offline = new DataAccessResourceFailureException("storage");
        switch (reason) {
            case "recovery" -> doThrow(offline).when(permissions).ensureRecovery();
            case "event" -> when(events.append(any())).thenThrow(offline);
            case "audit" -> doThrow(offline).when(audits).assertRecorded(7L, command, operation, "9");
            default -> throw new AssertionError(reason);
        }
        assertThatThrownBy(this::execute).isSameAs(offline);
        verify(commands, never()).complete(anyLong(), anyString(), anyString(), anyString());
    }

    /**
     * 无变化的资料提交仍给出可追溯回执，但不提升版本或发出权限变化事件。
     */
    @Test
    void unchangedProfileLocksUsersInOrderWithoutEvents() {
        when(change.get()).thenReturn(new MutationVO(null, "user", "2", 4));
        service.execute("account.contact", command, "2", "profile", 4, false, false, change);
        var order = inOrder(guard, users);
        order.verify(guard).shared();
        order.verify(users).lock(2L);
        order.verify(users).lock(7L);
        verify(guard, never()).increment();
        verifyNoInteractions(events, audits);
        verify(commands).complete(eq(7L), eq("account.contact"), eq(command), anyString());
    }
}
