package com.dataocean.module.iam.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.DataOceanProperties;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.iam.entity.dto.AuthenticationInvalidatedDTO;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.MapSession;
import org.springframework.session.Session;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * 可靠事件在消费失败、发布回包丢失与旧租约迟到时的重试边界。
 */
class OutboxDispatcherRecoveryTest {
    /**
     * 持久化事件和租约。
     */
    private final OutboxMapper outbox = mock(OutboxMapper.class);

    /**
     * 事件通道。
     */
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    /**
     * 提交发布前的本地消费。
     */
    private final OutboxLocalConsumer consumer = mock(OutboxLocalConsumer.class);

    /**
     * 领取、回执和重试的事务边界。
     */
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);

    /**
     * 实际事件编解码。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 生产默认派发配置。
     */
    private final DataOceanProperties settings = new DataOceanProperties();
    /**
     * 按账号查找现有会话。
     */
    private final FindByIndexNameSessionRepository<Session> sessions = mock();

    /**
     * 模拟流写入的实际回执。
     */
    private final StreamOperations<String, Object, Object> stream = mock();

    /**
     * 按真实租约顺序调用本地消费和发布。
     */
    private final OutboxDispatcher dispatcher = new OutboxDispatcher(
            outbox, redis, sessions, json, new TransactionTemplate(manager), settings, List.of(consumer));

    /**
     * 默认领取成功，每条事件保留独立的租约。
     */
    @BeforeEach
    void prepare() {
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(outbox.claim(anyString(), anyString())).thenReturn(1);
        when(outbox.delivered(anyString(), anyString())).thenReturn(1);
        when(outbox.retry(anyString(), anyString())).thenReturn(1);
        when(consumer.eventType()).thenReturn("local");
        when(redis.opsForStream()).thenReturn(stream);
        when(stream.add(anyString(), org.mockito.ArgumentMatchers.anyMap())).thenReturn(RecordId.of("1-0"));
    }

    /**
     * 仅构造派发所需的不可变事件内容。
     */
    private OutboxPO event(String id, String type, String payload) {
        var row = new OutboxPO();
        row.setEventId(id);
        row.setEventType(type);
        row.setPayload(payload);
        return row;
    }

    /**
     * 异常载荷、本地消费中断或登记重试失败，均不应阻塞已领取的其他事件。
     */
    @ParameterizedTest
    @ValueSource(strings = {"invalid", "consumer", "storage"})
    void isolatesFailureAndDeliversRemainingBatch(String reason) {
        var failed = event("broken", "invalid".equals(reason) ? "iam.authentication.invalidated" : "local", "{");
        var next = event("ok", "other", "{}");
        when(outbox.pending()).thenReturn(List.of(failed, next));
        when(consumer.consume(failed)).thenThrow(new IllegalStateException("local failure"));
        if ("storage".equals(reason)) {
            // 无法记录重试时只允许等待原租约到期。
            when(outbox.retry(eq("broken"), anyString())).thenThrow(new DataAccessResourceFailureException("storage"));
        }

        dispatcher.dispatch();

        verify(outbox).retry("broken", failed.getLeaseToken());
        verify(outbox, never()).delivered(eq("broken"), anyString());
        verify(outbox).delivered("ok", next.getLeaseToken());
        verify(stream).add(anyString(), argThat((Map<Object, Object> row) -> "ok".equals(row.get("eventId"))));
    }

    /**
     * 未拿到流写入编号不能确认事件送达，重投沿用同一事件编号。
     */
    @Test
    void retriesWithoutStreamAcknowledgement() {
        var row = event("stable", "other", "{}");
        when(outbox.pending()).thenReturn(List.of(row));
        when(stream.add(anyString(), org.mockito.ArgumentMatchers.anyMap())).thenReturn(null, RecordId.of("2-0"));

        dispatcher.dispatch();
        var lease = row.getLeaseToken();
        verify(outbox).retry("stable", lease);
        verify(outbox, never()).delivered(anyString(), anyString());

        dispatcher.dispatch();
        assertThat(row.getLeaseToken()).isNotEqualTo(lease);
        verify(outbox).delivered("stable", row.getLeaseToken());
        verify(stream, times(2))
                .add(anyString(), argThat((Map<Object, Object> value) -> "stable".equals(value.get("eventId"))));
    }

    /**
     * 失去领取或本地消费租约时均不再发布，不覆盖接管方状态。
     */
    @Test
    void doesNotPublishAfterLosingClaim() {
        var first = event("lost", "local", "{}");
        var second = event("expired", "local", "{}");
        when(outbox.pending()).thenReturn(List.of(first, second));
        when(outbox.claim(eq("lost"), anyString())).thenReturn(0);
        when(consumer.consume(second)).thenReturn(false);
        dispatcher.dispatch();
        verify(consumer, never()).consume(first);
        verify(consumer).consume(second);
        verifyNoInteractions(stream);
        verify(outbox, never()).retry(anyString(), anyString());
        verify(outbox, never()).delivered(anyString(), anyString());
    }

    /**
     * 索引中可能同时留有旧版、新版和已换账号的会话；迟到事件只能注销该账号旧版。
     */
    @Test
    void invalidatesOnlyOlderSessionsOfMatchingUser() {
        var row = event(
                "auth",
                "iam.authentication.invalidated",
                json.write(new AuthenticationInvalidatedDTO("7", 3L, "PASSWORD_CHANGED")));
        when(outbox.pending()).thenReturn(List.of(row));
        when(sessions.findByPrincipalName("7"))
                .thenReturn(Map.of(
                        "old", session("old", 7, 2), "new", session("new", 7, 3), "other", session("other", 8, 1)));
        dispatcher.dispatch();
        verify(sessions).deleteById("old");
        verify(sessions, never()).deleteById("new");
        verify(sessions, never()).deleteById("other");
        verify(outbox).receipt("auth", "SESSION_INVALIDATION");

        // 重投已有回执的事件，不重复触碰会话。
        when(outbox.hasReceipt("auth", "SESSION_INVALIDATION")).thenReturn(true);
        dispatcher.dispatch();
        verify(sessions).findByPrincipalName("7");
        verify(outbox).receipt("auth", "SESSION_INVALIDATION");
    }

    /**
     * 用真实安全上下文模拟不同账号版本。
     */
    private Session session(String id, long user, long version) {
        var result = new MapSession(id);
        var token = new UsernamePasswordAuthenticationToken(
                new IamPrincipal(user, version, "actor", "办理人"), null, List.of());
        result.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(token));
        return result;
    }
}
