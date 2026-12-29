package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.overview.OverviewQuery;
import com.dataocean.common.overview.OverviewSourceVO;
import com.dataocean.module.governance.mapper.GovernanceOverviewMapper;
import com.dataocean.module.governance.mapper.GovernanceOverviewMapper.Counts;
import com.dataocean.module.governance.mapper.GovernanceOverviewMapper.DetailRow;
import com.dataocean.module.governance.mapper.GovernanceProgressMapper;
import com.dataocean.module.governance.mapper.GovernanceProgressMapper.Progress;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.PermissionService;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 按真实截止时刻区分治理确认事件与期末进度，保留来源和下钻权限。
 */
class GovernanceOverviewTest {

    /**
     * 事件统计与当前身份范围。
     */
    private final GovernanceOverviewMapper changes = mock(GovernanceOverviewMapper.class);

    /**
     * 期末库存来自目录状态。
     */
    private final GovernanceProgressMapper progress = mock(GovernanceProgressMapper.class);

    /**
     * 下钻资格独立复核。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 复用共用日期解析、分页和正式查询分流。
     */
    private final GovernanceOverviewServiceImpl service =
            new GovernanceOverviewServiceImpl(mock(AuthorizationGuard.class), permissions, changes, progress);

    /**
     * 六月一日北京上午十点作为用户固定的统计截止时间。
     */
    private final LocalDateTime cutoff = LocalDateTime.of(2026, 6, 1, 2, 0);

    /**
     * 时间向后推进，仍须使用打开面板时的截止点。
     */
    private OverviewQuery request() {
        when(changes.now()).thenReturn(cutoff.plusDays(1));
        when(changes.sources()).thenReturn(List.of(new OverviewSourceVO("1", "站点")));
        var query = new OverviewQuery();
        query.setSourceId("1");
        query.setAsOf(cutoff.toInstant(ZoneOffset.UTC));
        query.setFromDate(cutoff.toLocalDate());
        query.setToDate(cutoff.toLocalDate());
        return query;
    }

    /**
     * 累计进度仅在汇总显示，不能把同一份库存重复计入日趋势。
     */
    @Test
    void usesTheSameCutoffForSummaryAndDrillDown() {
        var query = request();
        var start = cutoff.minusHours(10);
        when(changes.totals(eq(1L), eq(start), eq(cutoff), anyList()))
                .thenReturn(List.of(new Counts(0, 1, 2, 3, 4, 5), new Counts(1, 1, 2, 3, 4, 5)));
        when(progress.total(1L, cutoff)).thenReturn(new Progress(6, 7, 8));
        var view = service.overview(query);
        assertThat(view.getTotal().getComplete()).isEqualTo(6);
        assertThat(view.getPoints().get(0).getComplete()).isNull();
        assertThat(view.getTotal().getFieldConfirmed()).isEqualTo(2);
        var page = new Page<DetailRow>(1, 10, 1)
                .setRecords(List.of(new DetailRow("8", 1, "站点", 3, 5, "COLUMN", "编号", cutoff)));
        when(changes.details(any(), eq(1L), eq(start), eq(cutoff), eq("COLUMN")))
                .thenReturn(page);
        when(progress.details(any(), eq(1L), eq(cutoff), eq("COMPLETE"))).thenReturn(page);
        query.setMetric("COLUMN");
        assertThat(service.details(query).getItems().get(0).getTargetId()).isEqualTo("5");
        query.setMetric("COMPLETE");
        assertThat(service.details(query).getItems().get(0).getObjectId()).isEqualTo("3");
        verify(permissions, times(2)).require("governance.view");
    }

    /**
     * 不允许用未经授权的来源条件或未知枚举构造下钻。
     */
    @Test
    void refusesUnavailableSourcesAndUnsupportedMetrics() {
        var query = request();
        query.setMetric("unknown");
        assertThatThrownBy(() -> service.details(query)).isInstanceOf(BizIllegalException.class);
        query.setSourceId("2");
        assertThatThrownBy(() -> service.overview(query)).isInstanceOf(BizIllegalException.class);
        when(changes.sources()).thenReturn(List.of());
        query.setSourceId(null);
        assertThat(service.overview(query).getTotal()).isNull();
        verifyNoInteractions(progress);
    }
}
