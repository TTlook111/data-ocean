package com.dataocean.module.datasource.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.po.DatasourcePO;
import com.dataocean.module.datasource.mapper.CollectionScheduleMapper.ScheduleRow;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper.RevisionRow;
import com.dataocean.module.datasource.mapper.SourceStateMapper;
import com.dataocean.module.datasource.service.impl.CollectionServiceImpl;
import com.dataocean.module.datasource.source.SourceConnectionProperties;
import com.dataocean.module.iam.service.AuthorizationGuard;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 验证停机跨过多个采集周期后的追赶、到期告警和占位保护。
 */
class DatasourceSchedulerRecoveryTest {
    /**
     * 来源和修订。
     */
    private final DatasourceMapper sources = mock(DatasourceMapper.class);

    /**
     * 到期计划和游标。
     */
    private final SourceStateMapper schedules = mock(SourceStateMapper.class);

    /**
     * 领取入口。
     */
    private final CollectionServiceImpl collection = mock(CollectionServiceImpl.class);

    /**
     * 过期事件。
     */
    private final DatasourceEvents events = mock(DatasourceEvents.class);

    /**
     * 调度审计。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 独立来源事务。
     */
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    /**
     * 有效窗口内的重启时刻。
     */
    private final LocalDateTime now = LocalDateTime.of(2026, 1, 5, 3, 0);

    /**
     * 已经成功采集过的来源。
     */
    private final DatasourcePO source = new DatasourcePO();

    /**
     * 每天采集一次的固定修订。
     */
    private final RevisionRow revision = new RevisionRow(7L, 1, 2L, null, new RuntimePolicyDTO(), new byte[] {1});
    /**
     * 停机三天后恢复。上一周期已入队，重启时另有一条无法加锁的来源。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumesLatestCycleUnlessCredentialChangeBlocksIt(boolean blocked) {
        var settings = new SourceConnectionProperties();
        settings.setTimeZone("UTC");
        var clock = Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        var scheduler = new DatasourceScheduler(
                sources,
                schedules,
                collection,
                new TransactionTemplate(transactions),
                settings,
                events,
                audit,
                mock(AuthorizationGuard.class),
                clock);
        source.setId(1L);
        source.setLifecycle("ENABLED");
        source.setCurrentConnectionRevisionId(7L);
        source.setPendingChangeId(blocked ? "change" : null);
        when(schedules.due()).thenReturn(List.of(9L, 1L));
        when(sources.lock(9L)).thenThrow(new IllegalStateException("lock failed"));
        when(sources.lock(1L)).thenReturn(source);
        when(sources.revision(1L, 7L)).thenReturn(revision);
        var anchor = now.minusDays(3).minusMinutes(10);
        when(schedules.schedule(1L)).thenReturn(new ScheduleRow(false, anchor, 1, 2, null, anchor));
        when(schedules.stale(1L, revision.scopeKey())).thenReturn(true);

        scheduler.scan();

        verify(transactions).rollback(any());
        verify(transactions).commit(any());
        verify(events).stale(1L, 0, clock.instant());
        if (blocked) {
            // 延后检查，不能消费还没有接收的周期。
            verifyNoInteractions(collection, audit);
            verify(schedules).cursor(1L, 1L, now.plusSeconds(30));
        } else {
            // 重启只接收最新周期，下一次仍按原锚点排期。
            verify(collection)
                    .accept(
                            eq(source),
                            eq(revision),
                            anyString(),
                            any(),
                            isNull(),
                            eq(2),
                            eq(3L),
                            eq(now.minusMinutes(10)),
                            eq("UTC"));
            verify(schedules).cursor(1L, 3L, now.plusDays(1).minusMinutes(10));
            verify(audit).system(any(), eq("结构采集调度"));
        }
    }
}
