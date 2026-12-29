package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.PageQuery;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.knowledge.entity.dto.KnowledgePublishDTO.Confirm;
import com.dataocean.module.knowledge.entity.vo.KnowledgePublicationVO.Version;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationMapper.InsertBinding;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper.Scope;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 单文档发布要先验收，再切换，最后核实真实绑定。每个阶段独立验证失败边界。
 */
class KnowledgePublicationTest extends KnowledgeReleaseFixture {

    /**
     * 凭据只代表当前核对版本。
     */
    private Confirm request() {
        var input = new Confirm();
        input.setExpectedVersion(4);
        input.setReviewToken("reviewed");
        return input;
    }

    /**
     * 首次切换必须保存构建、题单、真实发布人及事件，写入后仍待核实。
     */
    @Test
    void publishesExactlyTheReviewedBuild() {
        var draft = binding(41, 10, null, null, false);
        var ready = task(draft, "READY_TO_PUBLISH");
        var preview = publications.preview(1, ready.id(), 4);
        assertThat(preview.beforeRevision()).isNull();
        assertThat(preview.verifiedChunks()).isEqualTo(2);
        assertThat(preview.runId()).isEqualTo("run-41");
        verifyNoInteractions(outbox, audit);
        when(bindings.switchBinding(eq(1L), eq(110L), isNull(), eq(5L), anyLong()))
                .thenReturn(1);
        when(bindings.advance(341, "READY_TO_PUBLISH", "PUBLISH_RECONCILE")).thenReturn(1);

        var receipt = publications.publish(1, ready.id(), command, request());
        long actual = Long.parseLong(receipt.getTargetId());
        assertThat(receipt.getVersion()).isEqualTo(5);
        verify(bindings).insert(new InsertBinding(actual, 110, 341, "build-41", "run-41", 441, 9, null, 7, command));
        verify(batches).add(actual, actual);
        verify(bindings, never()).markVerified(anyLong());
        var event = ArgumentCaptor.forClass(OutboxPO.class);
        verify(outbox).append(event.capture());
        assertThat(event.getValue().getEventType()).isEqualTo("knowledge.binding.switched");
        var body = json.mapper().readTree(event.getValue().getPayload());
        assertThat(body.path("bindingId").asString()).isEqualTo(receipt.getTargetId());
        assertThat(body.path("buildId").asString()).isEqualTo(preview.buildId());
        verify(audit).record(any());
    }

    /**
     * 原指针经过回退后可能再次相同，不能仅按编号接受旧候选。
     */
    @Test
    void rechecksEpochAndPermissionsAtCommitTime() {
        binding(40, 10, null, 40L, true);
        var draft = binding(41, 10, 40L, 40L, false);
        var row = task(draft, "READY_TO_PUBLISH");
        assertThat(publications.preview(1, row.id(), 4).beforeRevision()).isEqualTo(2);
        when(candidates.scope(1, 10)).thenReturn(new Scope(110, 40L, 7));
        assertThatThrownBy(() -> publications.publish(1, row.id(), command, request()))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("基础生效版本");
        when(candidates.scope(1, 10)).thenReturn(new Scope(110, 40L, 5));
        when(access.findSource(7, 1)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> publications.publish(1, row.id(), command, request()))
                .isInstanceOf(BizIllegalException.class);
        verify(bindings, never()).insert(any());
        verifyNoInteractions(outbox, audit);
    }

    /**
     * 另一事务赢得切换后，本次不得推进候选或发送成功事件。
     */
    @Test
    void failsOnConcurrentSwitchOrStaleVersion() {
        var row = task(binding(41, 10, null, null, false), "READY_TO_PUBLISH");
        assertThatThrownBy(() -> publications.preview(1, row.id(), 3)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> publications.publish(1, row.id(), command, request()))
                .isInstanceOf(BizIllegalException.class);
        verify(bindings, never()).advance(anyLong(), anyString(), anyString());
        verifyNoInteractions(outbox, audit);
    }

    /**
     * 已经切换的回执只能用同代次索引核实，旧轮次与混批核实均不得改动。
     */
    @Test
    void reconcilesExistingSwitchOnlyAfterTheIndexIsReadable() {
        var published = binding(41, 10, null, 41L, false);
        var row = task(published, "PUBLISH_RECONCILE");
        when(bindings.published(1, row.id())).thenReturn(published);
        when(batches.forBinding(41)).thenReturn(50L);
        assertThat(publications.result(1, row.id()).canReconcile()).isFalse();
        assertThatThrownBy(() -> publications.reconcile(1, row.id(), command, 4))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("批次");
        when(batches.forBinding(41)).thenReturn(41L);
        var pending = publications.result(1, row.id());
        assertThat(pending.canReconcile()).isTrue();
        assertThat(pending.active().availability()).isEqualTo("UNVERIFIED");
        publications.verifyCommitted(1, row.id(), 42);
        when(indexes.verify(any(), eq(441L), eq(9L), eq("proof-41")))
                .thenThrow(BizIllegalException.state("暂不可用"))
                .thenReturn(2);
        publications.verifyCommitted(1, row.id(), 41);
        verify(bindings, never()).markVerified(anyLong());

        when(bindings.markVerified(41)).thenReturn(1);
        when(bindings.advance(341, "PUBLISH_RECONCILE", "PUBLISHED")).thenReturn(1);
        when(batches.verify(41)).thenReturn(1);
        assertThat(publications.reconcile(1, row.id(), command, 4).getVersion()).isEqualTo(5);
        verify(progress).refresh(1);
        verify(bindings, never()).insert(any());
        verifyNoInteractions(outbox);
    }

    /**
     * 有管理入口并不自动拥有正文和上版内容读取权。
     */
    @Test
    void hidesBothVersionsFromReadersWithoutSourceAccess() {
        var previous = binding(40, 10, null, 41L, true);
        var current = binding(41, 10, 40L, 41L, true);
        task(current, "PUBLISHED");
        task(previous, "PUBLISHED");
        var allowed = publications.detail(1, 41);
        assertThat(allowed.previous().availability()).isEqualTo("SUPERSEDED");
        assertThat(allowed.current().availability()).isEqualTo("AVAILABLE");
        assertThat(allowed.previousContent()).isNotNull();
        assertThat(allowed.content()).isNotNull();
        when(access.findSource(7, 1)).thenReturn(Optional.empty());
        var hidden = publications.detail(1, 41);
        assertThat(hidden.content()).isNull();
        assertThat(hidden.previousContent()).isNull();
        assertThatThrownBy(() -> publications.detail(1, 99)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 版本状态按真实约束筛选并回落末页，暂停和待核实不能冒充普通可用。
     */
    @Test
    void filtersByCurrentAvailabilityBeforePaging() {
        var ok = binding(41, 10, null, 41L, true);
        task(ok, "PUBLISHED");
        var paused = binding(42, 11, null, 42L, true);
        var removed = binding(43, 12, null, 43L, true);
        var unreachable = binding(44, 13, null, 44L, true);
        when(versionUse.isPaused(111)).thenReturn(true);
        when(versionUse.isWithdrawn(43)).thenReturn(true);
        doThrow(BizIllegalException.state("依赖已变化")).when(versionUse).requireDependencies(source, unreachable);
        var page = new Page<Binding>(1, 100, false).setRecords(List.of(ok, paused, removed, unreachable));
        when(bindings.current(any(), eq(1L), isNull(), eq(""), eq(""), isNull()))
                .thenReturn(page);
        var request = new PageQuery();
        request.setPageNum(20L);
        for (var state : List.of("AVAILABLE", "PAUSED", "WITHDRAWN", "REVIEW_REQUIRED")) {
            // 每个筛选条件都只应找到一条，不能返回筛选前的总数。
            var result = publications.list(1, null, null, null, state, request);
            assertThat(result.getTotal()).isEqualTo(1);
            assertThat(result.getPageNum()).isEqualTo(1);
            assertThat(result.getItems()).extracting(Version::availability).containsExactly(state);
        }
        doThrow(BizIllegalException.state("模型停用")).when(models).verifyActive(9);
        assertThat(publications.detail(1, 41).current().availability()).isEqualTo("MODEL_UNAVAILABLE");
        assertThatThrownBy(() -> publications.list(1, null, null, null, "unknown", request))
                .isInstanceOf(BizIllegalException.class);
    }
}
