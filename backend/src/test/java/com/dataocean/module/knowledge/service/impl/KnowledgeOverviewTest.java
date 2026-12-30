package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.overview.OverviewQuery;
import com.dataocean.common.overview.OverviewSourceVO;
import com.dataocean.module.knowledge.mapper.KnowledgeOverviewMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeOverviewMapper.Volume;
import com.dataocean.module.knowledge.mapper.KnowledgeOverviewStateMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeOverviewStateMapper.Basis;
import com.dataocean.module.knowledge.mapper.KnowledgeOverviewStateMapper.State;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 知识概览和下钻须按同一截止时刻还原可用性，未知状态与明确不可用分别处理。
 */
class KnowledgeOverviewTest extends KnowledgeReleaseFixture {

    /**
     * 统计事实与历史状态保持各自的来源和时间语义。
     */
    private final KnowledgeOverviewMapper totals = mock(KnowledgeOverviewMapper.class);

    /**
     * 模拟各窗口实际命中的正式绑定。
     */
    private final KnowledgeOverviewStateMapper states = mock(KnowledgeOverviewStateMapper.class);

    /**
     * 使用实际依赖遍历和截止时间判定。
     */
    private final KnowledgeOverviewHistory history =
            new KnowledgeOverviewHistory(states, bindings, dependencies, catalog, versionUse);

    /**
     * 复用真实汇总和分页方法。
     */
    private final KnowledgeOverviewServiceImpl dashboard =
            new KnowledgeOverviewServiceImpl(guard, permissions, totals, history);

    /**
     * 统计期间固定为北京时间六月一日，期末对应 UTC 十六时。
     */
    private final LocalDateTime end = LocalDateTime.of(2026, 6, 1, 16, 0);

    /**
     * 只有来源一在当前可读范围内。
     */
    private OverviewQuery request() {
        when(totals.sources()).thenReturn(List.of(new OverviewSourceVO("1", "检修记录")));
        when(totals.now()).thenReturn(end.plusDays(3));
        var query = new OverviewQuery();
        query.setSourceId("1");
        query.setFromDate(end.toLocalDate());
        query.setToDate(end.toLocalDate());
        query.setMetric("AVAILABLE");
        return query;
    }

    /**
     * 原绑定的两个历史窗口共用相同源证据，但状态独立。
     */
    private State state(int ordinal, long id, boolean paused, Boolean model) {
        return new State(ordinal, 1, "检修记录", id - 30, id, id + 400, "记录" + id, true, paused, true, paused, model);
    }

    /**
     * 明确的暂停可以判定其依赖方不可用；没有模型历史证据时不能填零。
     */
    @Test
    void preservesUnknownAvailabilityAndIndependentActivityCounts() {
        var query = request();
        when(states.states(eq(1L), eq(end), anyList()))
                .thenReturn(List.of(
                        state(0, 41, false, null),
                        state(0, 42, false, true),
                        state(1, 41, false, null),
                        state(1, 42, false, true)));
        when(states.basis(1L)).thenReturn(List.of(new Basis(1, end.minusDays(2))));
        binding(41, 11, null, 41L, true);
        binding(42, 12, null, 42L, true);
        when(dependencies.requiredBindings(41)).thenReturn(List.of(42L));
        when(totals.totals(eq(1L), eq(end.minusDays(1)), eq(end), eq(end.plusDays(3)), anyList()))
                .thenReturn(List.of(new Volume(0, 1, 2, 3), new Volume(1, 1, 2, 3)));
        var summary = dashboard.overview(query);
        assertThat(summary.getPoints().get(0).getAvailable()).isNull();
        assertThat(summary.getTotal().getAvailable()).isNull();
        assertThat(summary.getTotal().getPublished()).isOne();
        assertThat(summary.getTotal().getUpdating()).isEqualTo(2);
        assertThatThrownBy(() -> dashboard.details(query))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("依据不完整");

        // 同一个未知模型的实际依赖处于暂停，此时能明确判定不可用。
        when(states.states(eq(1L), eq(end), anyList()))
                .thenReturn(List.of(
                        state(0, 41, false, null),
                        state(0, 42, true, true),
                        state(1, 41, false, null),
                        state(1, 42, true, true)));
        var confirmed = dashboard.overview(query).getTotal();
        assertThat(confirmed.getAvailable()).isZero();
        assertThat(confirmed.getPaused()).isOne();
        assertThat(confirmed.getForbidden()).isOne();
        assertThat(dashboard.details(query).getItems()).isEmpty();
        query.setMetric("PAUSED");
        query.setPageNum(10L);
        var page = dashboard.details(query);
        assertThat(page.getPageNum()).isOne();
        assertThat(page.getItems().get(0).getRevisionId()).isEqualTo("442");
        assertThat(page.getItems().get(0).getOccurredAt()).isEqualTo(end.toInstant(ZoneOffset.UTC));
    }

    /**
     * 截止时点之后的事实不能向前借用；当前状态则须重新调用正式问数门禁。
     */
    @Test
    void distinguishesCurrentAccessFromHistoricalEvidence() {
        var query = request();
        when(states.states(eq(1L), eq(end), anyList())).thenReturn(List.of(state(0, 41, false, true)));
        when(states.basis(1L)).thenReturn(List.of(new Basis(1, end)));
        assertThatThrownBy(() -> dashboard.details(query)).hasMessageContaining("依据不完整");
        when(totals.now()).thenReturn(end.minusHours(1));
        when(states.states(eq(1L), eq(end.minusHours(1)), anyList())).thenReturn(List.of(state(0, 41, false, true)));
        assertThat(dashboard.details(query).getTotal()).isOne();
        doThrow(BizIllegalException.denied()).when(versionUse).requireQueryableBinding(1, 41);
        assertThat(dashboard.details(query).getTotal()).isZero();
    }

    /**
     * 非授权来源和未知指标都不允许读取详细资料。
     */
    @Test
    void verifiesEachDrillDownPermissionBeforeLoadingFacts() {
        var query = request();
        query.setSourceId("99");
        assertThatThrownBy(() -> dashboard.overview(query)).isInstanceOf(BizIllegalException.class);
        query.setMetric("ANY");
        assertThatThrownBy(() -> dashboard.details(query)).isInstanceOf(BizIllegalException.class);
        query.setMetric("PUBLISHED");
        doThrow(BizIllegalException.denied()).when(permissions).require("releases.view");
        assertThatThrownBy(() -> dashboard.details(query)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(states);
        when(totals.sources()).thenReturn(List.of());
        query.setSourceId(null);
        assertThat(dashboard.overview(query).getTotal()).isNull();
    }
}
