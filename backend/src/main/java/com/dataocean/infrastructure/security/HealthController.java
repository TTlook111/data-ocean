package com.dataocean.infrastructure.security;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.common.result.Result;
import com.dataocean.module.iam.security.RequirePermission;

import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;

/**
 * 核对本批依赖是否可用，仅披露就绪状态。
 */
@RestController
@RequiredArgsConstructor
public class HealthController {

    /**
     * 平台 MySQL 的实际连接。
     */
    private final JdbcTemplate jdbc;

    /**
     * 浏览器会话使用的 Redis。
     */
    private final StringRedisTemplate redis;

    /**
     * 应用初始化和关闭阶段的真实就绪状态，包括首管理员的启动事务。
     */
    private final ApplicationAvailability availability;

    /**
     * 同时验证平台存储和会话存储，失败由统一边界返回。
     */
    @GetMapping("/api/v1/health")
    @RequirePermission(access = RequirePermission.Access.PUBLIC)
    public Result<HealthVO> health() {
        if (availability.getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC) {
            // 端口监听先于业务初始化完成，不能提前向部署探针报告可用。
            throw new BizIllegalException(ErrorCode.DEPENDENCY_UNAVAILABLE, "应用尚未就绪");
        }
        jdbc.queryForObject("SELECT 1", Integer.class);
        redis.execute(connection -> connection.ping(), true);
        return Result.success(new HealthVO("UP"));
    }

    /**
     * 不包含依赖地址、库名或凭据的最小健康结果。
     */
    @Data
    @AllArgsConstructor
    public static class HealthVO {

        /**
         * 当前依赖就绪状态。
         */
        private String status;
    }
}
