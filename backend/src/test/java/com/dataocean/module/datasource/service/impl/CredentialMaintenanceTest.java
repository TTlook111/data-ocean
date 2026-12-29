package com.dataocean.module.datasource.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.dto.SourceConfigurationDTO;
import com.dataocean.module.datasource.entity.po.CredentialChangePO;
import com.dataocean.module.datasource.entity.po.DatasourcePO;
import com.dataocean.module.datasource.mapper.CollectionMapper;
import com.dataocean.module.datasource.mapper.CredentialChangeMapper;
import com.dataocean.module.datasource.mapper.CredentialChangeRecordMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper.CredentialRow;
import com.dataocean.module.datasource.mapper.DatasourceMapper.RevisionRow;
import com.dataocean.module.datasource.mapper.DatasourceRecordMapper;
import com.dataocean.module.datasource.service.CollectionRunner;
import com.dataocean.module.datasource.service.DatasourceEvents;
import com.dataocean.module.datasource.source.SourceSecretCodec;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ReviewService;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 覆盖凭据替换在等待、拒绝、事务中断及恢复时的占位和审计。
 */
class CredentialMaintenanceTest {
    /**
     * 来源配置修订。
     */
    private final DatasourceMapper sources = mock(DatasourceMapper.class);

    /**
     * 来源占位。
     */
    private final SourceManagement management = mock(SourceManagement.class);

    /**
     * 生效与释放条件。
     */
    private final DatasourceRecordMapper records = mock(DatasourceRecordMapper.class);

    /**
     * 待核实替换请求。
     */
    private final CredentialChangeMapper changes = mock(CredentialChangeMapper.class);

    /**
     * 替换终态。
     */
    private final CredentialChangeRecordMapper decisions = mock(CredentialChangeRecordMapper.class);

    /**
     * 复核替换前的连接测试。
     */
    private final DatasourceServiceImpl connections = mock(DatasourceServiceImpl.class);

    /**
     * 隔离密钥。
     */
    private final SourceSecretCodec cipher = mock(SourceSecretCodec.class);

    /**
     * 替换人的当前权限。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 凭据审计。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 发起人状态。
     */
    private final IdentityDirectory users = mock(IdentityDirectory.class);

    /**
     * 成功替换通知。
     */
    private final DatasourceEvents events = mock(DatasourceEvents.class);

    /**
     * 事务提交与回滚。
     */
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    /**
     * 等待旧执行结束的来源。
     */
    private final DatasourcePO source = new DatasourcePO();

    /**
     * 待切换的新修订。
     */
    private final CredentialChangePO change = new CredentialChangePO();

    /**
     * 处理已接收的替换请求。
     */
    private final CredentialMaintenance maintenance = new CredentialMaintenance(
            sources,
            management,
            records,
            changes,
            decisions,
            mock(CollectionMapper.class),
            mock(CollectionRunner.class),
            connections,
            cipher,
            mock(ReviewService.class),
            permissions,
            mock(MutationService.class),
            audit,
            mock(AuthorizationGuard.class),
            users,
            events,
            mock(JsonCodec.class),
            new TransactionTemplate(transactions));
    /**
     * 原只读账号仍在使用，候选秘密单独保存。
     */
    @BeforeEach
    void prepare() {
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        source.setId(1L);
        source.setLifecycle("ENABLED");
        source.setName("源");
        source.setPendingChangeId("pending");
        source.setCurrentConnectionRevisionId(3L);
        when(management.source(1L, true)).thenReturn(source);
        change.setId("pending");
        change.setCommandId("cmd");
        change.setSourceId(1L);
        change.setActorId(2L);
        change.setCheckId(6L);
        change.setCandidateCredentialRevisionId(8L);
        change.setCandidateAccount("next");
        change.setBaseConnectionRevisionId(3L);
        when(changes.ready()).thenReturn(List.of(change));
        when(changes.change(1L, "pending")).thenReturn(change);
        when(users.account(2L)).thenReturn(new IdentityDirectory.Account(2L, "actor", "发起人", "ENABLED", false, 1L, 1));
        when(permissions.effective(2L)).thenReturn(Set.of("sources.view", "sources.edit"));
        when(sources.revision(1L, 3L)).thenAnswer(invocation -> {
            // 每次事务重读当前配置，避免沿用回滚前的候选账号。
            var config = new SourceConfigurationDTO();
            config.setAccount("old");
            return new RevisionRow(3L, 1, 4L, config, new RuntimePolicyDTO(), new byte[] {1});
        });
        when(changes.secret(change)).thenReturn(new CredentialRow("v", new byte[] {1}));
        when(cipher.decrypt(any(), any(), eq("v"))).thenReturn("synthetic");
        when(decisions.finish(eq("pending"), any(), any(), any(), any())).thenReturn(1);
        when(records.releaseCredentialChange(1L, "pending")).thenReturn(1);
    }

    /**
     * 旧连接未确认停止时不触碰秘密，也不释放替换占位。
     */
    @Test
    void waitsForRunningTask() {
        source.setActiveTaskId("old");
        maintenance.tick();
        verifyNoInteractions(cipher, connections, records, decisions, events, audit);
    }

    /**
     * 失权和复验过期均保留原修订并释放占位，失权后禁止解开候选秘密。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsStaleChange(boolean revoked) {
        if (revoked) {
            when(permissions.effective(2L)).thenReturn(Set.of("sources.view"));
        } else {
            doThrow(BizIllegalException.state("检查已过期"))
                    .when(connections)
                    .verifySavedCheck(eq("6"), eq(source), any(), any(), eq("synthetic"));
        }

        maintenance.tick();

        verify(decisions).finish(eq("pending"), eq("FAILED"), isNull(), eq("CREDENTIAL_CHANGE_REJECTED"), anyString());
        verify(records).releaseCredentialChange(1L, "pending");
        verify(sources, never()).insertConfiguration(anyLong(), anyLong(), anyInt(), anyLong(), any(), any(), any());
        verifyNoInteractions(events, audit);
        if (revoked) {
            verifyNoInteractions(cipher, connections);
        }
    }

    /**
     * 第一次写配置失败须回滚，后续调度按原请求重读并只发出一次成功通知。
     */
    @Test
    void retriesAfterFailedConfigurationWrite() {
        when(sources.insertConfiguration(
                        eq(1L),
                        eq(2L),
                        eq(2),
                        eq(8L),
                        argThat(config -> "next".equals(config.getAccount())),
                        any(),
                        any()))
                .thenReturn(9L);
        when(records.configure(eq(1L), eq(9L), eq("源"), any(), eq(false))).thenReturn(0, 1);

        maintenance.tick();
        verify(transactions).rollback(any());
        verifyNoInteractions(events, audit, decisions);
        verify(records, never()).releaseCredentialChange(anyLong(), any());

        maintenance.tick();
        verify(decisions).finish("pending", "APPLIED", 9L, null, null);
        verify(records).releaseCredentialChange(1L, "pending");
        verify(events).replaced(1L, 1, "cmd");
        verify(audit).system(any(), eq("凭据替换"));
        verify(transactions).commit(any());
    }
}
