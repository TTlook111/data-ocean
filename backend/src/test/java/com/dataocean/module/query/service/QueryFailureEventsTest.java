package com.dataocean.module.query.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.infrastructure.DataOceanProperties;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * 问数负责生成失败事件，事件绑定与可靠投递记录采用同一事务。
 */
class QueryFailureEventsTest {

    /**
     * 模拟问数平台记录及原失败状态。
     */
    private final QueryRequestMapper requests = mock(QueryRequestMapper.class);

    /**
     * 模拟可靠事件写入。
     */
    private final OutboxMapper outbox = mock(OutboxMapper.class);

    /**
     * 控制是否开启后台派发。
     */
    private final DataOceanProperties properties = mock(DataOceanProperties.class);

    /**
     * 保留事务模板回调，用存储故障验证回滚边界。
     */
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);

    /**
     * 执行实际失败事件生成流程。
     */
    private final QueryFailureEvents failures = new QueryFailureEvents(
            requests,
            outbox,
            new TransactionTemplate(manager),
            new JsonCodec(JsonMapper.builder().build()),
            mock(Fingerprints.class),
            properties);

    /**
     * 每个测试使用独立事务并启用可靠事件。
     */
    @BeforeEach
    void setUp() {
        when(manager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        when(properties.isOutboxEnabled()).thenReturn(true);
    }

    /**
     * 即使扫描结果异常包含撤权请求，也不写其关联或可靠事件。
     */
    @Test
    void promotesOnlyActualFailures() {
        when(requests.pendingIssueRequests()).thenReturn(List.of("failed", "denied"));
        var failed = request("failed", "TECHNICAL_FAILURE");
        var denied = request("denied", "PERMISSION_DENIED");
        when(requests.lock("failed")).thenReturn(failed);
        when(requests.lock("denied")).thenReturn(denied);
        when(requests.markIssueEvent(eq("failed"), anyString())).thenReturn(1);

        failures.promote();

        verify(requests).markIssueEvent(eq("failed"), anyString());
        verify(requests, never()).markIssueEvent(eq("denied"), anyString());
        verify(outbox).appendAt(any());
    }

    /**
     * 可靠事件无法写入时回滚原问标记，使原失败可以重新领取。
     */
    @Test
    void rollsBackMarkerWhenEventWriteFails() {
        when(requests.pendingIssueRequests()).thenReturn(List.of("failed"));
        var failed = request("failed", "TECHNICAL_FAILURE");
        when(requests.lock("failed")).thenReturn(failed);
        when(requests.markIssueEvent(eq("failed"), anyString())).thenReturn(1);
        doThrow(new DataIntegrityViolationException("fixture")).when(outbox).appendAt(any());

        failures.promote();

        verify(requests).markIssueEvent(eq("failed"), anyString());
        verify(manager).rollback(any());
        verify(manager, never()).commit(any());
    }

    /**
     * 只提供生成可靠事件所需的原失败终态和元数据。
     */
    private Request request(String id, String state) {
        var request = mock(Request.class);
        when(request.id()).thenReturn(id);
        when(request.state()).thenReturn(state);
        when(request.failureCode()).thenReturn("QUERY_RUNTIME_FAILURE");
        when(request.updatedAt()).thenReturn(LocalDateTime.of(2026, 12, 5, 12, 0));
        return request;
    }
}
