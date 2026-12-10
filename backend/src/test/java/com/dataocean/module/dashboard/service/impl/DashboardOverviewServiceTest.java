package com.dataocean.module.dashboard.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.overview.OverviewPeriod.Window;
import com.dataocean.common.overview.OverviewQuery;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.entity.vo.AccessSourceOptionVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.dashboard.entity.vo.DashboardOverviewVO.Point;
import com.dataocean.module.dashboard.mapper.DashboardOverviewMapper;
import com.dataocean.module.dashboard.mapper.DashboardOverviewMapper.Usage;
import com.dataocean.module.datasource.service.SourceOverviewService;
import com.dataocean.module.feedback.service.FeedbackOverviewService;
import com.dataocean.module.governance.service.GovernanceOverviewService;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.knowledge.service.KnowledgeOverviewService;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 核对稀疏数据库分组组装成连续趋势，以及同一范围的全期口径。
 */
class DashboardOverviewServiceTest {

    /**
     * 仅发出选定的获准来源，缺席的分组显示零次并且不重复计入总数。
     */
    @Test
    void fillsEmptyDaysAndAddsOnlyTheSelectedSourcesTrend() {
        var cutoff = LocalDateTime.parse("2026-12-05T03:00:00");
        var firstDay = LocalDate.parse("2026-12-03");
        var lastDay = LocalDate.parse("2026-12-05");
        var bounds = new Window(3, firstDay, lastDay, LocalDateTime.parse("2026-12-02T16:00:00"), cutoff);
        var mapper = mock(DashboardOverviewMapper.class);
        var access = mock(AccessScopeService.class);
        when(mapper.now()).thenReturn(cutoff);
        when(access.current(7L))
                .thenReturn(List.of(
                        new AccessScopeVO(new AccessSourceOptionVO("11", "选定来源"), List.of(), List.of()),
                        new AccessScopeVO(new AccessSourceOptionVO("12", "其他来源"), List.of(), List.of())));
        when(mapper.usage(eq(List.of(11L)), anyList(), any(Window.class), eq(cutoff)))
                .thenAnswer(invocation -> {
                    // 趋势分组排除全期窗口，查询范围保留北京时间边界和固定截止点。
                    List<Window> series = invocation.getArgument(1);
                    assertThat(series).extracting(Window::index).containsExactly(0, 1, 2);
                    assertThat(invocation.<Window>getArgument(2)).isEqualTo(bounds);
                    return List.of(new Usage(2, 5, 4), new Usage(0, 2, 1));
                });

        var service = new DashboardOverviewServiceImpl(
                mock(AuthorizationGuard.class),
                mock(PermissionService.class),
                access,
                mapper,
                mock(SourceOverviewService.class),
                mock(GovernanceOverviewService.class),
                mock(KnowledgeOverviewService.class),
                mock(FeedbackOverviewService.class));
        var query = new OverviewQuery();
        query.setFromDate(firstDay);
        query.setToDate(lastDay);
        query.setSourceId("11");
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        new IamPrincipal(7L, 1L, "viewer", "看板验收人员"), null, List.of()));
        try {
            // 分组输出按业务时间排序，没有事实的中间一天仍显示零次。
            var report = service.overview(query);
            assertThat(report.points()).extracting(Point::requests).containsExactly(2L, 0L, 5L);
            assertThat(report.points()).extracting(Point::delivered).containsExactly(1L, 0L, 4L);
            assertThat(report.total().requests()).isEqualTo(7L);
            assertThat(report.total().delivered()).isEqualTo(5L);
        } finally {
            // 不把测试身份传播到其他用例。
            SecurityContextHolder.clearContext();
        }
    }
}
