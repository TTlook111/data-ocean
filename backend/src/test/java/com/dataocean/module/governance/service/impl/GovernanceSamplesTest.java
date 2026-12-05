package com.dataocean.module.governance.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.datasource.mapper.GovernanceCatalogMapper.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceSourceRows;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.governance.mapper.GovernanceControlMapper;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper.Attempt;
import com.dataocean.module.governance.service.impl.GovernanceGenerationTasks.SampleContext;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 验证采样仍受现有授权，并按真实字段独立累计读取位置。
 */
class GovernanceSamplesTest {

    /**
     * 固定合法任务编号。
     */
    private static final String REQUEST = "c425a5c0-6450-457f-9821-b40217db970c";

    /**
     * 读取前的任务校验。
     */
    private final GovernanceGenerationTasks tasks = mock(GovernanceGenerationTasks.class);

    /**
     * 业务源访问边界。
     */
    private final GovernanceSourceRows rows = mock(GovernanceSourceRows.class);

    /**
     * 实际尝试和额度。
     */
    private final GovernanceSampleMapper attempts = mock(GovernanceSampleMapper.class);

    /**
     * 切换字段使用新字段的首行，同一字段再从已读的位置继续。
     */
    @Test
    void usesPriorRowsOfOnlyTheRequestedField() throws Exception {
        var source = mock(Source.class);
        var object = mock(ObjectRef.class);
        var field = new Column(11L, 12L, "status", "VARCHAR", true, null, 1);
        var context = new SampleContext(source, field, object, List.of(4, 8, 12), true);
        when(source.configurationId()).thenReturn(3L);
        when(tasks.sampleContext(REQUEST, 1, "status")).thenReturn(context);
        when(attempts.attempts(REQUEST))
                .thenReturn(List.of(
                        new Attempt(1, 8L, "SUCCEEDED", 4, "MEANING", "first"),
                        new Attempt(2, 11L, "SUCCEEDED", 6, "MEANING", "second")));
        when(rows.statement(source, object, "status")).thenReturn("bounded");
        when(rows.read(source, "bounded", 12, 6)).thenReturn(List.of("待收货", "采购成本 3.5"));
        when(attempts.finish(REQUEST, 3, "SUCCEEDED", 2)).thenReturn(1);

        var sample = service().read(REQUEST, 1, 3, "VALUE_FORMAT", "status");

        assertEquals(List.of("待收货", "[已遮盖]"), sample.values());
        assertEquals(0, sample.remaining());
        verify(attempts).reserve(REQUEST, 3, 11L, "VALUE_FORMAT", "bounded");
    }

    /**
     * 当前用户无权读该字段时，不访问业务库或占用真实读取轮次。
     */
    @Test
    void deniesBeforeReadingWhenTaskCannotAccessField() {
        when(tasks.sampleContext(REQUEST, 1, "secret")).thenThrow(BizIllegalException.denied());

        var sample = service().read(REQUEST, 1, 1, "MEANING", "secret");

        assertEquals("RESTRICTED", sample.status());
        assertTrue(sample.values().isEmpty());
        verifyNoInteractions(rows, attempts);
    }

    /**
     * 已读数据在外发前发现撤权时丢弃，读取轮次依然保留。
     */
    @Test
    void discardsValuesWhenAccessIsRevokedDuringRead() throws Exception {
        var source = mock(Source.class);
        var object = mock(ObjectRef.class);
        var field = new Column(11L, 12L, "status", "VARCHAR", true, null, 1);
        var context = new SampleContext(source, field, object, List.of(4, 8, 12), true);
        when(tasks.sampleContext(REQUEST, 1, "status")).thenReturn(context).thenThrow(BizIllegalException.denied());
        when(rows.statement(source, object, "status")).thenReturn("bounded");
        when(rows.read(source, "bounded", 4, 0)).thenReturn(List.of("待收货"));

        var sample = service().read(REQUEST, 1, 1, "MEANING", "status");

        assertEquals("RESTRICTED", sample.status());
        assertTrue(sample.values().isEmpty());
        verify(attempts).finish(REQUEST, 1, "DISCARDED", 1);
    }

    /**
     * 数据源授权、输出规则与字段控制随当前事实变化。
     */
    @Test
    void checksCurrentGrantsAndUseControlsForPreviouslySampledResults() {
        var sourceAccess = mock(AccessScopeService.class);
        var controls = mock(GovernanceControlMapper.class);
        var catalog = mock(GovernanceCatalog.class);
        var policy = new GovernanceSampleAccess(sourceAccess, controls, catalog);
        var source = mock(Source.class);
        var entry = mock(Entry.class);
        when(catalog.source(2L, false)).thenReturn(source);
        when(catalog.current(source, 5L)).thenReturn(entry);
        when(entry.column(11L)).thenReturn(new Column(11L, 14L, "status", "VARCHAR", true, null, 1));
        var prior = List.of(new Attempt(1, 11L, "SUCCEEDED", 2, "MEANING", "bounded"));
        var rule = new OutputRuleVO();
        rule.setContent(OutputRuleSupport.PROCUREMENT);
        when(sourceAccess.findSource(7L, 2L))
                .thenReturn(Optional.of(new AccessScopeVO(null, List.of(rule), List.of())));
        assertTrue(policy.allowsResult(7L, 2L, 5L, prior));
        assertFalse(policy.allowsField(2L, 5L, new Column(12L, 15L, "apiToken", "VARCHAR", true, null, 1), true));
        assertFalse(
                policy.allowsField(2L, 5L, new Column(13L, 16L, "purchaseUnitCost", "DECIMAL", true, null, 1), true));
        assertFalse(policy.allowsField(2L, 5L, new Column(14L, 17L, "price", "DECIMAL", true, null, 1), true));

        when(controls.blocked(2L, 5L, "COLUMN", 11L)).thenReturn(true);
        assertFalse(policy.allowsResult(7L, 2L, 5L, prior));
        when(controls.blocked(2L, 5L, "COLUMN", 11L)).thenReturn(false);

        // 问数新增的电话限制不改变治理采样的准入范围。
        rule.setContent(OutputRuleSupport.CUSTOMER_PHONE);
        assertTrue(policy.readableScope(7L, 2L).isEmpty());
        assertFalse(policy.allowsResult(7L, 2L, 5L, prior));

        when(sourceAccess.findSource(7L, 2L))
                .thenReturn(Optional.of(new AccessScopeVO(null, List.of(new OutputRuleVO()), List.of())));
        assertTrue(policy.readableScope(7L, 2L).isEmpty());
        when(sourceAccess.findSource(7L, 2L)).thenReturn(Optional.empty());
        assertFalse(policy.allowsResult(7L, 2L, 5L, prior));
    }

    /**
     * 以实际预约和终态回调验证行为，独立于平台库运行。
     */
    private GovernanceSamples service() {
        var tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(invocation -> {
            // 允许分别驱动读前预约和读后核权。
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });
        return new GovernanceSamples(tasks, rows, attempts, tx);
    }
}
