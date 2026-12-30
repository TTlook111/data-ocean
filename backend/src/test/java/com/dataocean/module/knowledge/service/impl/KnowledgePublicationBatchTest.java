package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.knowledge.entity.dto.KnowledgeBatchPublishDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeBatchSelectionDTO.Member;
import com.dataocean.module.knowledge.entity.vo.KnowledgePublicationBatchVO.Row;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationBatchMapper.Batch;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationMapper.InsertBinding;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * 串联整批选择、依赖冻结、提交和切换后核实，避免新旧绑定混用。
 */
class KnowledgePublicationBatchTest extends KnowledgeReleaseFixture {

    /**
     * 选择顺序与任务编号相反，禁止靠输入位置关联依赖。
     */
    private final List<Member> selected = List.of(new Member("242", 4), new Member("241", 4));

    /**
     * 第一篇引用第二篇，第二篇另有一个已发布的外部依赖。
     */
    private void prepare() {
        task(binding(41, 10, null, null, false), "READY_TO_PUBLISH");
        task(binding(42, 11, null, null, false), "READY_TO_PUBLISH");
        binding(50, 12, null, 50L, true);
        when(dependencies.requiredDocuments(441)).thenReturn(List.of(11L));
        when(dependencies.requiredDocuments(442)).thenReturn(List.of(12L));
    }

    /**
     * 预览和提交固定同一份选择。
     */
    private KnowledgeBatchPublishDTO request() {
        var input = new KnowledgeBatchPublishDTO();
        input.setMembers(selected);
        input.setReviewToken("reviewed");
        return input;
    }

    /**
     * 批内依赖指向本批新版本，批外依赖只使用当前已核实的入口。
     */
    @Test
    void pinsNewMembersAndKeepsCompatibleExternalDependencies() {
        prepare();
        var preview = group.preview(1, selected);
        assertThat(preview.reviewToken()).isEqualTo("reviewed");
        assertThat(preview.rows()).extracting(Row::taskId).containsExactly("241", "242");
        when(bindings.switchBinding(eq(1L), anyLong(), isNull(), eq(5L), anyLong()))
                .thenReturn(1);
        when(bindings.advance(anyLong(), eq("READY_TO_PUBLISH"), eq("PUBLISH_RECONCILE")))
                .thenReturn(1);
        var result = group.publish(1, command, request());
        var inserted = ArgumentCaptor.forClass(InsertBinding.class);
        verify(bindings, times(2)).insert(inserted.capture());
        var members = inserted.getAllValues();
        assertThat(members).extracting(InsertBinding::documentRevision).containsExactly(441L, 442L);
        assertThat(members).extracting(InsertBinding::command).doesNotHaveDuplicates();
        long batch = Long.parseLong(result.getTargetId());
        for (var member : members) {
            // 每一条切换都归属同一批次，不能有脱离批次的孤立成员。
            verify(batches).add(batch, member.id());
            verify(bindings).switchBinding(1, member.scope(), null, 5, member.id());
        }
        verify(dependencies).pin(members.get(0).id(), members.get(1).id());
        verify(dependencies).pin(members.get(1).id(), 50L);
        verify(outbox, times(2)).append(any());
    }

    /**
     * 任何成员不满足条件时，全批都不能写入或返回可提交凭据。
     */
    @ParameterizedTest
    @ValueSource(strings = {"cycle", "external", "unverified", "changed", "mixed", "stale"})
    void blocksIncompatibleCombinations(String change) {
        prepare();
        switch (change) {
            case "cycle" -> when(dependencies.requiredDocuments(442)).thenReturn(List.of(10L));
            case "external" -> {
                // 外部的已生效依赖仍固定本次将被替换的旧文档。
                binding(39, 10, null, 39L, true);
                when(dependencies.requiredBindings(50)).thenReturn(List.of(39L));
            }
            case "unverified" -> binding(50, 12, null, 50L, false);
            case "changed" -> when(bindings.activeForDocument(1, 12)).thenReturn(null);
            case "mixed" -> builds.candidate(1, 342).setEmbeddingRevisionId(18L);
            case "stale" -> task(binding(42, 11, null, null, false), "VALIDATING");
        }
        var preview = group.preview(1, selected);
        assertThat(preview.reviewToken()).isNull();
        assertThat(preview.rows()).anyMatch(row -> row.issue() != null);
        assertThatThrownBy(() -> group.publish(1, command, request())).isInstanceOf(BizIllegalException.class);
        verify(batches, never()).create(anyLong(), anyLong(), anyLong(), anyString());
        verify(bindings, never()).insert(any());
        verifyNoInteractions(audit, outbox);
    }

    /**
     * 重复任务和同文档的两份准备任务都不能重复占用一个范围。
     */
    @Test
    void rejectsRepeatedTasksOrDocuments() {
        prepare();
        var same = selected.get(0);
        assertThatThrownBy(() -> group.preview(1, List.of(same, same)))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("同一个发布任务");
        task(binding(43, 10, null, null, false), "READY_TO_PUBLISH");
        assertThatThrownBy(() -> group.preview(1, List.of(selected.get(1), new Member("243", 4))))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("同一份文档");
    }

    /**
     * 核实前发现任一成员被替换时连第一条也不确认，恢复一致后一次性核实。
     */
    @Test
    void verifiesTheWholeBatchBeforeMarkingAnyMember() {
        task(binding(41, 10, null, 41L, false), "PUBLISH_RECONCILE");
        task(binding(42, 11, null, 42L, false), "PUBLISH_RECONCILE");
        when(batches.get(1, 60)).thenReturn(new Batch(60, null));
        when(batches.members(60)).thenReturn(List.of(41L, 42L));
        when(batches.forBinding(41)).thenReturn(60L);
        assertThat(group.forBinding(1, 41).status()).isEqualTo("PUBLISH_RECONCILE");
        binding(42, 11, null, 52L, false);
        group.verifyCommitted(1, 60);
        verify(bindings, never()).markVerified(anyLong());
        binding(42, 11, null, 42L, false);
        when(bindings.markVerified(anyLong())).thenReturn(1);
        when(bindings.advance(anyLong(), eq("PUBLISH_RECONCILE"), eq("PUBLISHED")))
                .thenReturn(1);
        when(batches.verify(60)).thenReturn(1);
        assertThat(group.reconcile(1, 60, command).getVersion()).isEqualTo(2);
        verify(bindings).markVerified(41);
        verify(bindings).markVerified(42);
        verify(progress).refresh(1);
        when(batches.get(1, 60)).thenReturn(new Batch(60, now));
        assertThat(group.result(1, 60).status()).isEqualTo("PUBLISHED");
        group.verifyCommitted(1, 60);
        verify(batches).verify(60);
        when(batches.members(60)).thenReturn(List.of(41L, 99L));
        assertThatThrownBy(() -> group.result(1, 60))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("不完整");
    }
}
