package com.dataocean.module.datasource.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.dto.SourceConfigurationDTO;
import com.dataocean.module.datasource.entity.po.CollectionSnapshotPO;
import com.dataocean.module.datasource.entity.po.CollectionTaskPO;
import com.dataocean.module.datasource.entity.po.DatasourcePO;
import com.dataocean.module.datasource.mapper.CatalogMapper;
import com.dataocean.module.datasource.mapper.CollectionMapper;
import com.dataocean.module.datasource.mapper.CollectionMapper.Execution;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper.CredentialRow;
import com.dataocean.module.datasource.mapper.DatasourceMapper.RevisionRow;
import com.dataocean.module.datasource.source.SourceJdbc;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.datasource.source.SourceProbe;
import com.dataocean.module.datasource.source.SourceSecretCodec;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.iam.service.PermissionService;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 验证采集调度、租约接管和失败后的目录保护。
 */
class CollectionRunnerTest {
    /**
     * 来源锁和凭据修订。
     */
    private final DatasourceMapper sources = mock(DatasourceMapper.class);

    /**
     * 持久化的任务、租约和执行凭据。
     */
    private final CollectionMapper tasks = mock(CollectionMapper.class);

    /**
     * 候选结构存储。
     */
    private final CatalogMapper catalog = mock(CatalogMapper.class);

    /**
     * 正式目录切换边界。
     */
    private final CatalogPublication publication = mock(CatalogPublication.class);

    /**
     * 源端只读连接。
     */
    private final SourceJdbc jdbc = mock(SourceJdbc.class);

    /**
     * 隔离平台密钥。
     */
    private final SourceSecretCodec cipher = mock(SourceSecretCodec.class);

    /**
     * 会话定位信息。
     */
    private final JsonCodec json = mock(JsonCodec.class);

    /**
     * 终态审计。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 复核发起人。
     */
    private final IdentityDirectory users = mock(IdentityDirectory.class);

    /**
     * 观察回滚和提交。
     */
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);

    /**
     * 固定租约判断时刻。
     */
    private final Clock clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);

    /**
     * 平台当前时间。
     */
    private final LocalDateTime now = LocalDateTime.now(clock);

    /**
     * 已占用任务名额的数据源。
     */
    private final DatasourcePO source = new DatasourcePO();

    /**
     * 持有租约的采集任务。
     */
    private final CollectionTaskPO task = new CollectionTaskPO();

    /**
     * 发起人有效权限。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 通过正式调度入口触发恢复。
     */
    private final CollectionRunner runner = new CollectionRunner(
            sources,
            tasks,
            catalog,
            publication,
            jdbc,
            new SourceProbe(jdbc),
            cipher,
            mock(SecretKeyProvider.class),
            json,
            new TransactionTemplate(manager),
            mock(AuthorizationGuard.class),
            users,
            permissions,
            audit,
            clock);

    /**
     * 事务锁定前的排队记录。
     */
    private final CollectionTaskPO pending = new CollectionTaskPO();

    /**
     * 从固定版本的来源和任务还原现场，所有网络调用均在边界隔离。
     */
    @BeforeEach
    void setUp() {
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        source.setId(1L);
        source.setLifecycle("ENABLED");
        source.setActiveTaskId("t");
        source.setCurrentConnectionRevisionId(7L);
        when(sources.lock(1L)).thenReturn(source);
        var config = new SourceConfigurationDTO();
        config.setDatabaseType("MYSQL");
        config.setPort(3306);
        when(sources.revision(1L, 7L))
                .thenReturn(new RevisionRow(7L, 1, 5L, config, new RuntimePolicyDTO(), new byte[] {1}));
        when(sources.credential(1L, 7L)).thenReturn(new CredentialRow("v1", new byte[] {1}));
        when(cipher.decrypt(any(), eq("datasource:credential:1"), eq("v1"))).thenReturn("synthetic");
        task.setId("t");
        task.setSourceId(1L);
        task.setConfigRevisionId(7L);
        task.setState("RUNNING");
        task.setLeaseOwner("old");
        task.setLeaseUntil(now.minusSeconds(1));
        task.setExecutionDeadlineAt(now.plusMinutes(1));
        when(tasks.task("t", false)).thenReturn(task);
        when(tasks.task("t", true)).thenReturn(task);
        when(tasks.finishWithoutCatalog(eq(task), anyString(), any(), any())).thenReturn(true);
    }

    /**
     * 释放每个场景专用的工作线程。
     */
    @AfterEach
    void stop() {
        runner.shutdown();
    }

    /**
     * 一条来源修订损坏时，同轮其他来源仍需回收超期任务并处理新队列。
     */
    @Test
    void isolatesBrokenRecoveryAndStillDrainsQueue() {
        var broken = new CollectionTaskPO();
        broken.setId("broken");
        broken.setSourceId(2L);
        broken.setState("RUNNING");
        broken.setExecutionState("UNKNOWN");
        broken.setLeaseUntil(now.plusSeconds(25));
        when(tasks.recoverable()).thenReturn(List.of("broken", "t"));
        when(tasks.task("broken", false)).thenReturn(broken);
        when(tasks.task("broken", true)).thenReturn(broken);
        when(sources.revision(2L, 0L)).thenThrow(new IllegalStateException("unreadable revision"));

        runner.tick();

        verify(tasks, Mockito.timeout(3000)).queued();
        verify(tasks).takeOver(task);
        verify(tasks).finishWithoutCatalog(eq(task), eq("FAILED"), eq("WORKER_INTERRUPTED"), anyString());
        verify(tasks, never()).finishWithoutCatalog(eq(broken), any(), any(), any());
        verifyNoInteractions(publication);
    }

    /**
     * 用保存的执行标识还原观察目标。
     */
    private Session outstandingSession() {
        when(tasks.recoverable()).thenReturn(List.of("t"));
        var session = new Session("db", 10L, "time", "marker");
        when(cipher.decrypt(any(), eq("datasource:execution:e"), eq("v1"))).thenReturn("saved");
        when(json.read("saved", Session.class)).thenReturn(session);
        return session;
    }

    /**
     * 未确认停止时保留占位，既不能宣告取消也不能发布半成品。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retainsUnknownSessionUntilObservationSucceeds(boolean connectionFails) throws SQLException {
        task.setCancelRequestedAt(now);
        task.setFailureCode("SOURCE_NETWORK");
        task.setFailureMessage("原连接中断");
        task.setExecutionState("UNKNOWN");
        task.setLeaseUntil(now.plusSeconds(10));
        var observer = mock(Connection.class);
        var session = outstandingSession();
        when(tasks.outstanding("t"))
                .thenReturn(List.of(new Execution("e", "v1:AQ==".getBytes(StandardCharsets.US_ASCII))));
        if (connectionFails) {
            // 连观察连接都无法建立时，继续保留原任务。
            when(jdbc.open(any(), any(), any())).thenThrow(new SQLException("offline", "08001"));
        } else {
            // 观察到原会话仍在运行时，不能把本地请求取消当作停止证明。
            when(jdbc.open(any(), any(), any())).thenReturn(observer);
            when(jdbc.isStopped(eq(observer), any(), eq(session))).thenReturn(false);
        }

        runner.tick();

        verify(tasks, Mockito.timeout(3000)).queued();
        verify(tasks, never()).takeOver(any());
        verify(tasks).uncertain(task, "SOURCE_NETWORK", "原连接中断");
        verify(tasks, never()).stopped(any());
        verify(tasks, never()).finishWithoutCatalog(any(), any(), any(), any());
        verifyNoInteractions(publication, audit);
    }

    /**
     * 重启后收到停止证明才允许完成取消，失败原因为空且不发布目录。
     */
    @Test
    void confirmsOldSessionBeforeCancelling() throws SQLException {
        task.setCancelRequestedAt(now);
        var observer = mock(Connection.class);
        var session = outstandingSession();
        when(tasks.outstanding("t"))
                .thenReturn(List.of(new Execution("e", "v1:AQ==".getBytes(StandardCharsets.US_ASCII))))
                .thenReturn(List.of());
        when(jdbc.open(any(), any(), any())).thenReturn(observer);
        when(jdbc.isStopped(eq(observer), any(), eq(session))).thenReturn(true);

        runner.tick();

        verify(tasks, Mockito.timeout(3000)).queued();
        var order = inOrder(tasks, jdbc, observer, audit);
        order.verify(tasks).takeOver(task);
        order.verify(jdbc).isStopped(eq(observer), any(), eq(session));
        order.verify(tasks).stopped("e");
        order.verify(observer).close();
        order.verify(tasks).finishWithoutCatalog(task, "CANCELLED", null, null);
        order.verify(audit).system(any(), eq("结构采集"));
        verifyNoInteractions(publication);
    }

    /**
     * 以排队状态进入领取事务，领取成功后重新读取持有租约的任务。
     */
    private Connection queued() throws SQLException {
        pending.setId("t");
        pending.setState("QUEUED");
        pending.setSourceId(1L);
        pending.setConfigRevisionId(7L);
        pending.setQueueDeadlineAt(now.plusMinutes(1));
        when(tasks.queued()).thenReturn(List.of("t"));
        when(tasks.task("t", false)).thenReturn(pending, task);
        when(tasks.task("t", true)).thenReturn(pending, task);
        when(tasks.claim(eq(pending), anyString(), eq(600))).thenReturn(true);
        when(tasks.pulse(eq(task), anyString())).thenReturn(true);
        when(tasks.enumerated(eq(task), anyInt())).thenReturn(true);
        when(tasks.attempted(eq(task), anyBoolean())).thenReturn(true);
        var snapshot = new CollectionSnapshotPO();
        snapshot.setId(21L);
        when(tasks.snapshot("t")).thenReturn(snapshot);
        var connection = mock(Connection.class);
        when(jdbc.open(any(), any(), any())).thenReturn(connection);
        when(jdbc.session(eq(connection), any(), any())).thenReturn(new Session("db", 10L, "time", "marker"));
        when(jdbc.readOnlySafety(eq(connection), any())).thenReturn(true);
        when(cipher.version()).thenReturn("v1");
        when(cipher.encrypt(any(), any(), eq("v1"))).thenReturn(new byte[] {1});
        return connection;
    }

    /**
     * 连接建立前断网可在同一领取和期限内重试；发布前再次检查发起人资格。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retriesBeforeReadingAndRechecksAdmission(boolean revoked) throws SQLException {
        var connection = queued();
        when(jdbc.open(any(), any(), any()))
                .thenThrow(new SQLException("retry", "08001"))
                .thenReturn(connection);
        if (revoked) {
            // 领取后发起人失效，不能再把已读快照切成正式目录。
            task.setActorId(18L);
            pending.setActorId(18L);
            var actor = mock(IdentityDirectory.Account.class);
            when(actor.getLifecycle()).thenReturn("ENABLED");
            when(users.account(18L)).thenReturn(actor, null);
            when(permissions.effective(18L)).thenReturn(Set.of("collections.view", "collections.collect"));
        }

        runner.tick();

        verify(audit, Mockito.timeout(3000)).system(any(), eq("结构采集"));
        verify(jdbc, times(2)).open(any(), any(), any());
        verify(tasks).claim(any(), anyString(), anyInt());
        verify(connection).close();
        if (revoked) {
            verify(tasks).finishWithoutCatalog(eq(task), eq("FAILED"), eq("COLLECTION_NOT_ADMITTED"), anyString());
            verifyNoInteractions(publication);
        } else {
            verify(publication).publish(source, task);
            verify(tasks, never()).finishWithoutCatalog(any(), any(), any(), any());
        }
    }

    /**
     * 已经保存的候选不能拼接重试结果，重新枚举变化或读取中断均需保留上次正式目录。
     */
    @ParameterizedTest
    @CsvSource({"08001,SOURCE_NETWORK", "changed,SOURCE_STRUCTURE_UNSTABLE", "unreadable,SOURCE_STRUCTURE_INCOMPLETE"})
    void neverPublishesMixedSnapshots(String fault, String expected) throws SQLException {
        var connection = queued();
        var ref = new ObjectRef("db", "s", "asset", "TABLE", null, "1", null);
        var structure = new Structure(ref, List.of(), List.of(), List.of(), List.of());
        var enumeration = when(jdbc.enumerate(eq(connection), any())).thenReturn(List.of(ref));
        if ("08001".equals(fault)) {
            // 首次完整读取后复查清单时断网，不能重新开始采集。
            enumeration.thenThrow(new SQLException("interrupted", "08001"));
        } else {
            enumeration.thenReturn(List.of());
        }
        boolean complete = !"unreadable".equals(fault);
        if (complete) {
            when(jdbc.read(eq(connection), any(), eq(ref))).thenReturn(structure);
            task.setCompleteCount(1);
        } else {
            when(jdbc.read(eq(connection), any(), eq(ref))).thenThrow(new SQLException("denied", "42501"));
        }

        runner.tick();

        verify(audit, Mockito.timeout(3000)).system(any(), eq("结构采集"));
        verify(tasks).finishWithoutCatalog(eq(task), eq("FAILED"), eq(expected), anyString());
        verify(tasks).attempted(task, complete);
        verify(jdbc).open(any(), any(), any());
        verify(publication, never()).publish(any(), any());
    }

    /**
     * 旧执行代次失去租约后即使能确认停止，也无权结束新代次。
     */
    @Test
    void leavesNewerLeaseUntouchedAfterLosingHeartbeat() throws SQLException {
        queued();
        when(tasks.pulse(task, "CONNECTING")).thenReturn(false);
        var replacement = new CollectionTaskPO();
        replacement.setState("RUNNING");
        replacement.setRunVersion(2);
        when(tasks.task("t", true)).thenReturn(pending, replacement);

        runner.tick();

        verify(manager, Mockito.timeout(3000).times(2)).commit(any());
        verify(tasks, never()).finishWithoutCatalog(any(), any(), any(), any());
        verifyNoInteractions(jdbc, audit, publication);
    }
}
