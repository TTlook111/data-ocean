package com.dataocean.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;

import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 启动任务结束前不报告业务就绪。
 */
class HealthControllerTest {

    /**
     * 验证端口已监听、启动任务还未完成时的健康边界。
     */
    @Test
    void refusesTrafficUntilStartupCompleted() {
        var jdbc = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var availability = mock(ApplicationAvailability.class);
        var controller = new HealthController(jdbc, redis, availability);
        when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);
        assertThatThrownBy(controller::health)
                .isInstanceOfSatisfying(BizIllegalException.class, error -> assertThat(error.getCode())
                        .isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE.getCode()));
        verifyNoInteractions(jdbc, redis);

        // 启动完成后继续原有依赖探测并返回就绪。
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        assertThat(controller.health().getData().getStatus()).isEqualTo("UP");
    }
}
