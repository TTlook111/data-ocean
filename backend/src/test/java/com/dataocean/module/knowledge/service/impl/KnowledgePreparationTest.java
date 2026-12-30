package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentUpdateDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeReleaseScopeDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeRevisionConfirmDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Content;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Section;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Document;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Revision;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper.Scope;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseTaskMapper.Task;
import com.dataocean.module.knowledge.service.KnowledgeChapterProjection;
import com.dataocean.module.knowledge.service.KnowledgeDocuments;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.knowledge.service.KnowledgeReleasePreflight;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 从原稿、确认指针到发布准备，保证未确认内容不会进入正式发布范围。
 */
class KnowledgePreparationTest extends KnowledgeReleaseFixture {

    /**
     * 仅隔离内部正文核对和发布前题单检查，保留真实文档行为。
     */
    private final KnowledgeChapterProjection projection = mock(KnowledgeChapterProjection.class);

    /**
     * 生产文档服务负责确认与修订。
     */
    private final KnowledgeDocuments editor = new KnowledgeDocuments(
            documents,
            bindings,
            catalog,
            mock(GovernanceKnowledgeService.class),
            references,
            projection,
            links,
            commands,
            permissions,
            audit,
            json);

    /**
     * 文档准入由发布预检另行核对。
     */
    private final KnowledgeReleasePreflight preflight = mock(KnowledgeReleasePreflight.class);

    /**
     * 保存的准备任务不可复用其他文档的发布范围。
     */
    private final KnowledgeReleases releases =
            new KnowledgeReleases(catalog, preflight, documents, candidates, tasks, commands, permissions, audit, json);

    /**
     * 文档有新草稿，原确认修订仍有效。
     */
    private final Document current = new Document(10, 1, "新稿", 21, 20L, 7L, now, 3);

    /**
     * 章节引用精确到对应修订。
     */
    private final List<Reference> refs = List.of(new Reference(0, 1, 3, 1, "TABLE", 3, 4, 5, true, "台账"));

    /**
     * 构造两个独立修订，模拟实时查看和历史回看。
     */
    @BeforeEach
    void twoRevisions() {
        var approved = new Content("旧稿", "编号", "", List.of("编号规则"), List.of(new Section("规则", "原编号")));
        var draft = new Content("新稿", "编号", "", List.of("编号规则"), List.of(new Section("规则", "新编号")));
        var older = new Revision(20, 10, 1, json.write(approved), 7, now.minusDays(1));
        var newer = new Revision(21, 10, 2, json.write(draft), 7, now);
        when(documents.get(1, 10)).thenReturn(current);
        when(preflight.document(1, 10)).thenReturn(current);
        when(documents.revision(10, 20)).thenReturn(older);
        when(documents.revision(10, 21)).thenReturn(newer);
        when(documents.history(10)).thenReturn(List.of(newer, older));
        when(documents.references(21)).thenReturn(refs);
    }

    /**
     * 草稿、历史和需重新确认三个状态均要准确反映，不得串用历史正文或当前依据。
     */
    @Test
    void keepsHistoricalTextAndRevalidatesCurrentFacts() {
        when(dependencies.requiredDocuments(21)).thenReturn(List.of(11L));
        when(documents.get(1, 11)).thenReturn(new Document(11, 1, "编码册", 30, 30L, 7L, now, 1));
        var active = editor.detail(1, 10, null);
        assertThat(active.getDocument().getState()).isEqualTo("DRAFT");
        assertThat(active.getRequiredDocuments().get(0).title()).isEqualTo("编码册");
        assertThat(active.getReferences().get(0).getFactRevisionId()).isEqualTo("4");
        assertThat(active.getHistory()).hasSize(2);
        when(documents.get(1, 10)).thenReturn(new Document(10, 1, "新稿", 21, 21L, 7L, now, 4));
        doThrow(BizIllegalException.state("依据变化")).when(references).verify(source, refs);
        var past = editor.detail(1, 10, 20L);
        assertThat(past.getContent().getTitle()).isEqualTo("旧稿");
        assertThat(past.getDocument().getState()).isEqualTo("REVIEW");
        assertThat(past.getReferences()).isEmpty();
        assertThatThrownBy(() -> editor.detail(1, 10, 99L)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 未修改的保存不增加版本；只改备注也须保存，且不清空原文档依赖。
     */
    @Test
    void retainsDocumentLinksAndDetectsNoteOnlyEdits() {
        var draft = new KnowledgeDocumentUpdateDTO();
        draft.setExpectedVersion(3);
        draft.setTitle("新稿");
        draft.setPurpose("编号");
        draft.setQuestions(List.of("编号规则"));
        var section = new KnowledgeDocumentDraftDTO.Section();
        section.setTitle("规则");
        section.setBody("新编号");
        draft.setSections(List.of(section));
        when(references.capture(source, draft)).thenReturn(refs);
        when(dependencies.requiredDocuments(21)).thenReturn(List.of(11L));
        assertThat(editor.draft(1, 10, command, draft).getVersion()).isEqualTo(3);
        verifyNoInteractions(audit);
        section.setEditorNote("内部记录");
        when(documents.advance(eq(1L), eq(10L), eq(3), eq("新稿"), anyLong())).thenReturn(1);
        assertThat(editor.draft(1, 10, command, draft).getVersion()).isEqualTo(4);
        verify(dependencies).add(anyLong(), eq(11L));
        verify(documents).reference(anyLong(), eq(refs.get(0)));
        draft.setRequiredDocuments(List.of("10"));
        assertThatThrownBy(() -> editor.draft(1, 10, command, draft)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 必须核对最新文档正文，不能凭历史修订号或失效的核对结果确认。
     */
    @Test
    void confirmsOnlyTheVerifiedHead() {
        var input = new KnowledgeRevisionConfirmDTO();
        input.setExpectedVersion(3);
        input.setRevisionId("20");
        assertThatThrownBy(() -> editor.confirm(1, 10, command, input)).isInstanceOf(BizIllegalException.class);
        input.setRevisionId("21");
        when(projection.requireConsistent(eq(source), anyList(), eq(refs)))
                .thenThrow(BizIllegalException.state("正文变化"))
                .thenReturn(List.of(new KnowledgeChapterProjection.Projection("规则", "新编号", true, "新编号")));
        assertThatThrownBy(() -> editor.confirm(1, 10, command, input)).hasMessageContaining("正文变化");
        verify(documents, never()).confirm(anyLong(), anyLong(), anyInt(), anyLong(), anyLong());
        when(documents.confirm(1, 10, 3, 21, 7)).thenReturn(1);
        assertThat(editor.confirm(1, 10, command, input).getVersion()).isEqualTo(4);
        verify(documents).recordConfirmation(10, 21, 7);
    }

    /**
     * 发布使用原确认标题，准备任务可建立独立范围但不能向前借用新稿。
     */
    @Test
    void preparesOnlyConfirmedRevisionAndAdjustsByVersion() {
        var input = new KnowledgeReleaseScopeDTO();
        input.setDocumentId("10");
        input.setDocumentRevisionId("21");
        assertThatThrownBy(() -> releases.prepare(1, command, input)).hasMessageContaining("确认修订已变化");
        input.setDocumentRevisionId("20");
        releases.prepare(1, command, input);
        var id = ArgumentCaptor.forClass(Long.class);
        verify(candidates).createScope(id.capture(), eq(1L), eq(10L));
        verify(tasks).insert(anyLong(), eq(id.getValue()), eq(20L), eq("旧稿"), eq(7L));
        when(candidates.scope(1, 10)).thenReturn(new Scope(id.getValue(), null, 0));
        var task = new Task(8, 10, 20, null, null, "旧稿", null, null, "PREPARED", null, 4, now);
        when(tasks.get(1, 8)).thenReturn(task);
        input.setExpectedVersion(3);
        assertThatThrownBy(() -> releases.adjustScope(1, 8, command, input)).isInstanceOf(BizIllegalException.class);
        input.setExpectedVersion(4);
        assertThat(releases.adjustScope(1, 8, command, input).getVersion()).isEqualTo(4);
        when(preflight.document(1, 10)).thenReturn(new Document(10, 1, "新稿", 21, 21L, 7L, now, 4));
        input.setDocumentRevisionId("21");
        when(tasks.adjust(8, id.getValue(), 21, "新稿", 5)).thenReturn(0, 1);
        assertThatThrownBy(() -> releases.adjustScope(1, 8, command, input)).isInstanceOf(BizIllegalException.class);
        assertThat(releases.adjustScope(1, 8, command, input).getVersion()).isEqualTo(5);
    }
}
