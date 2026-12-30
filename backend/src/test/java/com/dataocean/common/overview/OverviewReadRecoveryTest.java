package com.dataocean.common.overview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.Fingerprints;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 统计回读凭据仅在当前请求有效，异常退出后不得复用上次授权或污染原查询。
 */
class OverviewReadRecoveryTest {
    /**
     * 隔离真实密钥及当前机器时钟之外的摘要服务。
     */
    private final Fingerprints signatures = mock(Fingerprints.class);

    /**
     * 统计读取入口。
     */
    private final OverviewRefresh refresh = new OverviewRefresh(signatures);

    /**
     * 模拟异常后重新读取同一组参数。
     */
    private final OverviewQuery query = new OverviewQuery();

    /**
     * 固定数据库时刻。
     */
    private final LocalDateTime now = LocalDateTime.of(2026, 12, 2, 3, 30);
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
     * 先完成核权再抛出存储异常，恢复时必须再次核权并下发新快照。
     */
    @Test
    void clearsValidationWhenAggregationFails() {
        login(9L);
        query.setAsOf(now.toInstant(ZoneOffset.UTC));
        var period = OverviewPeriod.resolve(query, now, true);
        when(signatures.command(anyString(), anyString(), any())).thenReturn(new byte[32]);
        var unavailable = new DataAccessResourceFailureException("offline");

        assertThatThrownBy(() -> refresh.read("source", query, "-", () -> {
                    // 即使已经为本次读取生成凭据，也不允许将失败结果缓存。
                    assertThat(query.matchesSnapshot(period, 2L, List.of("7"))).isFalse();
                    throw unavailable;
                }))
                .isSameAs(unavailable);
        assertThat(query.usesRefreshValidation()).isFalse();

        var result = refresh.read("source", query, "-", () -> {
            assertThat(query.matchesSnapshot(period, 2L, List.of("7"))).isFalse();
            return "current";
        });
        assertThat(result.getHeaders().getCacheControl()).contains("no-store");
        var issued = result.getHeaders().getFirst(OverviewRefresh.HEADER);
        assertThat(issued).isNotBlank();
        assertThat(result.getBody().getData()).isEqualTo("current");
        var reuse = refresh.read(
                "source", query, issued, () -> query.matchesSnapshot(period, 2L, List.of("7")) ? null : "reload");
        assertThat(reuse.getHeaders().getFirst(OverviewRefresh.HEADER)).isEqualTo(issued);
        assertThat(reuse.getBody().getData()).isNull();
        assertThat(query.usesRefreshValidation()).isFalse();
    }

    /**
     * 失权先于聚合时也要释放核对状态，普通读取不返回空数据占位。
     */
    @Test
    void normalReadAfterEarlyDenial() {
        login(9L);
        assertThatThrownBy(() -> refresh.read("dashboard", query, "-", () -> {
                    throw new IllegalStateException("denied");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(query.usesRefreshValidation()).isFalse();
        var response = refresh.read("dashboard", query, null, () -> 12);
        assertThat(response.getHeaders().getFirst(OverviewRefresh.HEADER)).isNull();
        assertThat(response.getBody().getData()).isEqualTo(12);
        verifyNoInteractions(signatures);
    }

    /**
     * 自然周和月分组都不能越过用户范围，最后一个区间采用实际截止时刻。
     */
    @ParameterizedTest
    @CsvSource({"2026-09-01,WEEK", "2025-12-17,MONTH"})
    void clipsPartialPeriodsAndLastWindow(LocalDate from, String grain) {
        query.setFromDate(from);
        query.setToDate(now.toLocalDate());
        var period = OverviewPeriod.resolve(query, now, true);
        var windows = period.windowsWithTotal();
        assertThat(period.grain()).isEqualTo(grain);
        assertThat(windows.get(0).fromDate()).isEqualTo(from);
        assertThat(windows.get(windows.size() - 2).end()).isEqualTo(now);
        assertThat(windows.get(windows.size() - 1).start())
                .isEqualTo(period.bounds().start());
        for (int i = 1; i < windows.size() - 1; i++) {
            // 相邻分组覆盖连续自然日，不重叠也没有间隙。
            assertThat(windows.get(i).start()).isEqualTo(windows.get(i - 1).end());
        }
    }
}
