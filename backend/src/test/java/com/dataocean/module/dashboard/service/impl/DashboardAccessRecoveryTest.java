package com.dataocean.module.dashboard.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.overview.OverviewQuery;
import com.dataocean.common.overview.OverviewSourceVO;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.entity.vo.AccessSourceOptionVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.dashboard.mapper.DashboardOverviewMapper;
import com.dataocean.module.datasource.entity.vo.SourceOverviewVO;
import com.dataocean.module.datasource.service.SourceOverviewService;
import com.dataocean.module.feedback.entity.vo.FeedbackOverviewVO;
import com.dataocean.module.feedback.service.FeedbackOverviewService;
import com.dataocean.module.governance.entity.vo.GovernanceOverviewVO;
import com.dataocean.module.governance.service.GovernanceOverviewService;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.knowledge.entity.vo.KnowledgeOverviewVO;
import com.dataocean.module.knowledge.service.KnowledgeOverviewService;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 总览刷新必须按当前权限重新选取面板，并防止失效的旧筛选扩大统计范围。
 */
class DashboardAccessRecoveryTest {
    /**
     * 按板块即时核权。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 个人当前可见来源。
     */
    private final AccessScopeService access = mock(AccessScopeService.class);

    /**
     * 统一截止时刻及问数趋势。
     */
    private final DashboardOverviewMapper mapper = mock(DashboardOverviewMapper.class);

    /**
     * 采集趋势。
     */
    private final SourceOverviewService sources = mock(SourceOverviewService.class);

    /**
     * 治理趋势。
     */
    private final GovernanceOverviewService governance = mock(GovernanceOverviewService.class);

    /**
     * 知识统计。
     */
    private final KnowledgeOverviewService knowledge = mock(KnowledgeOverviewService.class);

    /**
     * 反馈趋势。
     */
    private final FeedbackOverviewService feedback = mock(FeedbackOverviewService.class);

    /**
     * 聚合展示。
     */
    private final DashboardOverviewServiceImpl service = new DashboardOverviewServiceImpl(
            mock(AuthorizationGuard.class), permissions, access, mapper, sources, governance, knowledge, feedback);

    /**
     * 固定所有模块的截止时刻。
     */
    private final LocalDateTime cutoff = LocalDateTime.of(2026, 1, 2, 8, 0);

    /**
     * 保留当前聚焦的来源和日期。
     */
    private final OverviewQuery query = new OverviewQuery();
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
     * 使用统一时间和单日窗口，区分趋势和期间总数。
     */
    @BeforeEach
    void prepare() {
        login(7L);
        when(mapper.now()).thenReturn(cutoff);
        when(permissions.has(anyString())).thenReturn(true);
        when(mapper.sources()).thenReturn(List.of(new OverviewSourceVO("11", "资料库")));
        query.setFromDate(cutoff.toLocalDate());
        query.setToDate(cutoff.toLocalDate());
        query.setSourceId("11");
    }

    /**
     * 刷新后失去来源且没有全局面板权限时应拒绝旧筛选，不自动改查全部来源。
     */
    @Test
    void refusesStaleFilterInsteadOfExpandingIt() {
        when(permissions.has(anyString())).thenReturn(false);
        assertThatThrownBy(() -> service.overview(query)).isInstanceOf(BizIllegalException.class);
        query.setSourceId(null);
        var empty = service.overview(query);
        assertThat(empty.sources()).isEmpty();
        assertThat(empty.points()).isEmpty();
        assertThat(empty.total()).isNull();
        verifyNoInteractions(sources, governance, knowledge, feedback);
        verify(mapper, never()).usage(any(), any(), any(), any());
    }

    /**
     * 问数和反馈要求实际访问权，管理汇总权限不能替代来源授权。
     */
    @Test
    void separatesPanelVisibilityFromPersonalAccess() {
        when(permissions.has("governance-dashboard.view")).thenReturn(false);
        when(permissions.has("knowledge-dashboard.view")).thenReturn(false);
        var day = cutoff.toLocalDate();
        var point = new SourceOverviewVO.Point(day, day, 2, 1, 0, 0, null);
        var report = new SourceOverviewVO(List.of(), cutoff.toInstant(ZoneOffset.UTC), "DAY", List.of(point), point);
        when(sources.overview(any())).thenReturn(report);

        var result = service.overview(query);

        assertThat(result.panels()).containsExactly("collections");
        assertThat(result.total().succeeded()).isEqualTo(2L);
        assertThat(result.total().requests()).isNull();
        assertThat(result.total().added()).isNull();
        verifyNoInteractions(governance, knowledge, feedback);
        verify(mapper, never()).usage(any(), any(), any(), any());
    }

    /**
     * 单模块故障应中断本次汇总，恢复后按同一截止时刻读取各自的趋势和合计。
     */
    @Test
    void reloadsAuthorizedPanelsAfterDependencyRecovers() {
        when(access.current(7L))
                .thenReturn(List.of(new AccessScopeVO(new AccessSourceOptionVO("11", "资料库"), List.of(), List.of())));
        var day = cutoff.toLocalDate();
        var at = cutoff.toInstant(ZoneOffset.UTC);
        var collection = new SourceOverviewVO.Point(day, day, 1, 0, 0, 0, null);
        when(sources.overview(any()))
                .thenReturn(new SourceOverviewVO(List.of(), at, "DAY", List.of(collection), collection));
        var confirmed = mock(GovernanceOverviewVO.Point.class);
        when(confirmed.getTableConfirmed()).thenReturn(6L);
        when(governance.overview(any()))
                .thenReturn(new GovernanceOverviewVO(List.of(), at, "DAY", List.of(confirmed), confirmed));
        var document = mock(KnowledgeOverviewVO.Point.class);
        when(document.getAvailable()).thenReturn(4L);
        when(knowledge.overview(any()))
                .thenReturn(new KnowledgeOverviewVO(List.of(), at, "DAY", List.of(document), document));
        var issue = mock(FeedbackOverviewVO.Point.class);
        when(issue.getAdded()).thenReturn(2L);
        when(feedback.overview(any()))
                .thenThrow(new DataAccessResourceFailureException("offline"))
                .thenReturn(new FeedbackOverviewVO(List.of(), at, "DAY", List.of(issue), issue));

        assertThatThrownBy(() -> service.overview(query)).isInstanceOf(DataAccessResourceFailureException.class);
        var result = service.overview(query);

        assertThat(result.panels())
                .containsExactlyInAnyOrder("collections", "governance", "knowledge", "query", "feedback");
        assertThat(result.total().tableConfirmed()).isEqualTo(6L);
        assertThat(result.total().available()).isEqualTo(4L);
        assertThat(result.total().added()).isEqualTo(2L);
        verify(feedback, times(2))
                .overview(argThat(input -> "11".equals(input.getSourceId()) && at.equals(input.getAsOf())));
    }
}
