package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.knowledge.entity.dto.KnowledgeBatchRollbackDTO;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationBatchMapper.Batch;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationBatchMapper.Rollback;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * 同源整批回退仅允许直接上一版，回退后必须逐一核对真实生效入口。
 */
class KnowledgeRollbackTest extends KnowledgeReleaseFixture {

    /**
     * 通过生产发布批次服务定位成员，执行真实版本检查、依赖投影和切换。
     */
    private final KnowledgeRollbacks service = new KnowledgeRollbacks(
            catalog,
            group,
            bindings,
            batches,
            builds,
            documents,
            references,
            validations,
            links,
            versionUse,
            models,
            indexes,
            reviews,
            commands,
            permissions,
            guard,
            audit,
            outbox,
            json);

    /**
     * 文档十原先依赖文档十一的上一版，当前依赖则已随发布一起推进。
     */
    @BeforeEach
    void releasedPair() {
        when(batches.get(1, 60)).thenReturn(new Batch(60, now));
        when(batches.members(60)).thenReturn(List.of(41L, 42L));
        binding(41, 10, 31L, 41L, true);
        binding(42, 11, 32L, 42L, true);
        candidate(binding(31, 10, null, 41L, true));
        candidate(binding(32, 11, null, 42L, true));
        when(dependencies.requiredBindings(31)).thenReturn(List.of(32L));
        when(models.requireBinding("rag-embedding")).thenReturn(9L);
    }

    /**
     * 操作者必须提交已核对范围与独立原因。
     */
    private KnowledgeBatchRollbackDTO request() {
        var request = new KnowledgeBatchRollbackDTO();
        request.setReviewToken("reviewed");
        request.setReason("  清除问题版本  ");
        return request;
    }

    /**
     * 同一范围的暂停在回退后仍保留，提交时只能切换对应的原代次。
     */
    @Test
    void switchesToTheProjectedPairAndAwaitsActualVerification() {
        when(versionUse.isPaused(110)).thenReturn(true);
        var preview = service.preview(1, 60);
        assertThat(preview.reviewToken()).isEqualTo("reviewed");
        assertThat(preview.rows().get(0).paused()).isTrue();
        assertThat(preview.rows().get(0).targetBindingId()).isEqualTo("31");
        when(bindings.switchBinding(1, 110, 41L, 5, 31)).thenReturn(1);
        when(bindings.switchBinding(1, 111, 42L, 5, 32)).thenReturn(1);
        var result = service.rollback(1, 60, command, request());
        long id = Long.parseLong(result.getTargetId());
        verify(batches).rollback(id, 60, 7, command, "清除问题版本");
        verify(bindings).switchBinding(1, 110, 41L, 5, 31);
        verify(bindings).switchBinding(1, 111, 42L, 5, 32);
        verifyNoInteractions(outbox);
        when(batches.rolled(60)).thenReturn(new Rollback(id, 7, "清除问题版本", now, null));

        // 第一篇已切回，第二篇尚未切回时不发送完成事件。
        binding(31, 10, null, 31L, true);
        service.verifyCommitted(1, 60, id);
        verify(batches, never()).verifyRollback(anyLong());
        binding(32, 11, null, 32L, true);
        when(batches.verifyRollback(id)).thenReturn(1);
        assertThat(service.reconcile(1, 60, command).getVersion()).isEqualTo(2);
        var event = ArgumentCaptor.forClass(OutboxPO.class);
        verify(outbox).append(event.capture());
        assertThat(event.getValue().getEventType()).isEqualTo("knowledge.batch.rolled-back");
        assertThat(json.mapper().readTree(event.getValue().getPayload()).get("bindingIds"))
                .isEqualTo(json.mapper().readTree("[\"31\",\"32\"]"));
        when(batches.rolled(60)).thenReturn(new Rollback(id, 7, "清除问题版本", now, now));
        when(batches.latestRollbackBatch(1, 31)).thenReturn(60L);
        var history = group.rollbackForBinding(1, 31);
        assertThat(history.status()).isEqualTo("ROLLED_BACK");
        assertThat(history.rows().get(0).paused()).isTrue();
    }

    /**
     * 单个失效成员使整批计划作废，预检结果必须列出具体阻断。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "replaced",
                "first",
                "withdrawn",
                "pending",
                "model",
                "index",
                "outside",
                "prior",
                "proof",
                "already",
                "source"
            })
    void refusesUnsafeRollbackBeforeFirstSwitch(String condition) {
        switch (condition) {
            case "replaced" -> binding(52, 11, 42L, 52L, true);
            case "first" -> binding(42, 11, null, 42L, true);
            case "withdrawn" -> when(versionUse.isWithdrawn(32)).thenReturn(true);
            case "pending" -> when(batches.rollbackPending(111)).thenReturn(true);
            case "model" -> when(models.requireBinding("rag-embedding")).thenReturn(8L);
            case "index" -> when(builds.get("build-32")).thenReturn(null);
            case "outside" -> {
                // 批外文档仍按新版本引用当前绑定，不能随本批静默改写。
                var dependent = binding(51, 12, null, 51L, true);
                when(bindings.referrers(1, 11)).thenReturn(List.of(dependent));
                when(dependencies.requiredBindings(51)).thenReturn(List.of(42L));
            }
            case "prior" -> when(batches.get(1, 60)).thenReturn(new Batch(60, null));
            case "proof" -> doThrow(BizIllegalException.state("题目已失效"))
                    .when(validations)
                    .requireRollbackEvidence(eq(source), any(Binding.class));
            case "already" -> when(batches.rolled(60)).thenReturn(new Rollback(8, 7, "已处理", now, null));
            case "source" -> when(catalog.source(eq(1L), anyBoolean()))
                    .thenReturn(new Source(1, "站点", "DISABLED", 2L, 3L, 1, false, null, null, null, null));
        }
        var preview = service.preview(1, 60);
        assertThat(preview.reviewToken()).isNull();
        assertThat(preview.rows()).anyMatch(row -> row.issue() != null);
        assertThatThrownBy(() -> service.rollback(1, 60, command, request())).isInstanceOf(BizIllegalException.class);
        verify(bindings, never()).switchBinding(anyLong(), anyLong(), any(), anyLong(), anyLong());
        verifyNoInteractions(outbox, audit);
    }

    /**
     * 已核实的回退不再重复投递，权限失效和错误代次也不能完成原回退。
     */
    @Test
    void rejectsForeignOrRepeatedAcknowledgement() {
        assertThatThrownBy(() -> service.reconcile(1, 60, command)).isInstanceOf(BizIllegalException.class);
        when(batches.rolled(60)).thenReturn(new Rollback(9, 7, "已处理", now, now));
        service.verifyCommitted(1, 60, 8);
        service.verifyCommitted(1, 60, 9);
        doThrow(BizIllegalException.denied()).when(versionUse).requireOperator(1);
        service.verifyCommitted(1, 60, 9);
        verify(batches, never()).verifyRollback(anyLong());
        verifyNoInteractions(outbox, audit);
    }
}
