package com.dataocean.common.overview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.infrastructure.Fingerprints;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 快照核对必须同时满足刷新周期、当前权限和完整统计条件。
 */
class OverviewRefreshTest {

    /**
     * 测试中的数据库时点和业务日固定，避免跨日影响条件。
     */
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");

    /**
     * 测试使用可重复的摘要，实际核验仍走应用的 HMAC 服务。
     */
    private final Fingerprints fingerprints = fingerprintService();

    /**
     * 三种查询的快照各自到期，轻量确认不会续期。
     */
    @Test
    void expiresLiveHistoryAndFixedSnapshotsAtTheirOwnIntervals() {
        var live = query("2026-12-04");
        var history = query("2026-12-03");
        var fixed = query("2026-12-04");
        fixed.setAsOf(NOW);

        // 两组账号错开实时重算，其他区间保留固定周期。
        assertExpiry(live, 8L, 15_000);
        assertExpiry(live, 9L, 12_000);
        assertExpiry(history, 9L, 60_000);
        assertExpiry(fixed, 9L, 120_000);
    }

    /**
     * 跨用户、入口、权限版本或统计页的旧凭据一律要求重新读取。
     */
    @Test
    void bindsTheTokenToTheExactUserViewPermissionsAndPage() {
        var query = query("2026-12-04");
        var fixed = period(query);
        var first = check("governance.details", 9L, "-", 0);
        assertThat(first.current(query, fixed, 5L, List.of("1", "2"))).isFalse();
        String known = first.token();

        // 授权和具体范围分别发生变化时都不能保留旧统计。
        assertThat(check("governance.details", 9L, known, 4500).current(query, fixed, 6L, List.of("1", "2")))
                .isFalse();
        assertThat(check("governance.details", 9L, known, 4500).current(query, fixed, 5L, List.of("1")))
                .isFalse();
        assertThat(check("governance.overview", 9L, known, 4500).current(query, fixed, 5L, List.of("1", "2")))
                .isFalse();
        assertThat(check("governance.details", 10L, known, 4500).current(query, fixed, 5L, List.of("1", "2")))
                .isFalse();
        query.setPageNum(2L);
        assertThat(check("governance.details", 9L, known, 4500).current(query, fixed, 5L, List.of("1", "2")))
                .isFalse();
        query.setPageNum(1L);
        query.setMetric("COLUMN");
        assertThat(check("governance.details", 9L, known, 4500).current(query, fixed, 5L, List.of("1", "2")))
                .isFalse();
    }

    /**
     * 验证相同凭据在到期前可继续确认、到期时必须重算。
     */
    private void assertExpiry(OverviewQuery query, long user, long limit) {
        var period = period(query);
        var first = check("dashboard.overview", user, "-", 0);
        assertThat(first.current(query, period, 5L, List.of("1"))).isFalse();
        var current = check("dashboard.overview", user, first.token(), limit - 1);
        assertThat(current.current(query, period, 5L, List.of("1"))).isTrue();
        assertThat(current.token()).isEqualTo(first.token());
        var expired = check("dashboard.overview", user, first.token(), limit);
        assertThat(expired.current(query, period, 5L, List.of("1"))).isFalse();
        assertThat(expired.token()).isNotEqualTo(first.token());
    }

    /**
     * 在固定服务器时钟上制造指定年龄的回读。
     */
    private OverviewRefresh.Check check(String view, long user, String token, long elapsed) {
        return new OverviewRefresh.Check(fingerprints, view, user, token, NOW.toEpochMilli() + elapsed);
    }

    /**
     * 使用共同日期解析器得出本次比较的有效期间。
     */
    private OverviewPeriod period(OverviewQuery query) {
        return OverviewPeriod.resolve(query, LocalDateTime.ofInstant(NOW, ZoneOffset.UTC), true);
    }

    /**
     * 准备只改动关键结束日期的同一统计查询。
     */
    private OverviewQuery query(String toDate) {
        var query = new OverviewQuery();
        query.setFromDate(LocalDate.parse("2020-01-01"));
        query.setToDate(LocalDate.parse(toDate));
        return query;
    }

    /**
     * 用确定性摘要核对快照签名的实际字段投入。
     */
    private Fingerprints fingerprintService() {
        var service = mock(Fingerprints.class);
        when(service.command(anyString(), anyString(), any())).thenAnswer(call -> {
            // 模拟摘要对入口、参数、当前权限和授权来源变化敏感。
            String canonical = Arrays.deepToString(call.getArguments());
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        });
        return service;
    }
}
