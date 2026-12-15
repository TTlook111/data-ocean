package com.dataocean.module.model.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.overview.OverviewPeriod.Window;
import com.dataocean.infrastructure.persistence.MapperTestConfiguration;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.model.entity.query.ModelCallQuery;
import com.dataocean.module.model.entity.vo.ModelCallVO;
import com.dataocean.module.model.mapper.ModelCallOverviewMapper;
import com.dataocean.module.model.mapper.ModelMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 调用记录沿用概览权限和期间，模型与节点条件作用于分页前的回执。
 */
class ModelCallOverviewServiceTest {

    /**
     * 验证诊断权限，不额外要求模型配置维护权限。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 提供可控的平台库时钟。
     */
    private final ModelCallOverviewMapper overview = mock(ModelCallOverviewMapper.class);

    /**
     * 隔离实际回执库。
     */
    private final ModelMapper models = mock(ModelMapper.class);

    /**
     * 复用正式的日期和分页处理。
     */
    private final ModelCallOverviewServiceImpl service =
            new ModelCallOverviewServiceImpl(mock(AuthorizationGuard.class), permissions, overview, models);

    /**
     * 上海业务日从前一天 UTC 16 点开始，下钻仍截至原概览时刻。
     */
    @Test
    void keepsSnapshotAndLiteralKeyword() {
        var query = new ModelCallQuery();
        var day = LocalDate.of(2026, 12, 12);
        query.setFromDate(day);
        query.setToDate(day);
        query.setAsOf(Instant.parse("2026-12-12T03:00:00Z"));
        query.setMetric("uncertain");
        query.setKeyword("  model_%  ");
        query.setNodeCode("intent");
        var window = new Window(0, day, day, day.minusDays(1).atTime(16, 0), day.atTime(3, 0));
        when(overview.now()).thenReturn(day.atTime(5, 0));
        when(models.calls(any(), eq(window), eq("uncertain"), eq("model_%"), eq("intent")))
                .thenReturn(new Page<ModelCallVO>(1, 10, 24));

        assertThat(service.calls(query).getTotal()).isEqualTo(24);
        verify(permissions).require("diagnostics.view");
    }

    /**
     * 未知状态与倒置日期不得回退成全量查询。
     */
    @Test
    void rejectsInvalidFilters() {
        var query = new ModelCallQuery();
        query.setMetric("unknown");
        assertThatThrownBy(() -> service.calls(query)).isInstanceOf(BizIllegalException.class);
        query.setMetric(null);
        query.setFromDate(LocalDate.of(2026, 12, 12));
        query.setToDate(LocalDate.of(2026, 12, 11));
        when(overview.now()).thenReturn(LocalDateTime.of(2026, 12, 15, 1, 0));
        assertThatThrownBy(() -> service.calls(query)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(models);
    }

    /**
     * 从正式 XML 生成 SQL，核对历史节点别名、状态互斥及字面匹配参数。
     */
    @Test
    void filtersHistoricalReceiptsBeforePagination() {
        var configuration = new MapperTestConfiguration();
        configuration.addMapper(ModelMapper.class);
        var calls = configuration.getMappedStatement(ModelMapper.class.getName() + ".calls");
        var sql = calls.getBoundSql(
                        Map.of("keyword", "model_%", "nodeCode", "table-description", "metric", "uncertain"))
                .getSql();
        assertThat(sql)
                .contains(
                        "LOCATE(?, c.name)",
                        "LOCATE(?, g.model_name)",
                        "'TABLE_EXPLANATION'",
                        "g.failure_code='MODEL_RESULT_UNKNOWN'")
                .doesNotContain("model_%");
        assertThat(calls.getBoundSql(Map.of("metric", "failed", "nodeCode", "intent"))
                        .getSql())
                .contains("g.node_code = ?", "!= 'MODEL_RESULT_UNKNOWN'")
                .doesNotContain("LOCATE(");
        assertThat(calls.getBoundSql(Map.of("metric", "succeeded")).getSql()).contains("g.state='SUCCEEDED'");
        assertThat(calls.getBoundSql(Map.of()).getSql()).doesNotContain("LOCATE(", "g.node_code =", "g.state='");
    }
}
