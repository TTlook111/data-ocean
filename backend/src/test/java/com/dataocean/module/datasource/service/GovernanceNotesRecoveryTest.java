package com.dataocean.module.datasource.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.datasource.entity.po.BusinessNotePO;
import com.dataocean.module.datasource.entity.po.BusinessNoteRevisionPO;
import com.dataocean.module.datasource.entity.po.NoteAttachmentPO;
import com.dataocean.module.datasource.mapper.BusinessNoteMapper;
import com.dataocean.module.datasource.mapper.BusinessNoteReadMapper;
import com.dataocean.module.datasource.mapper.BusinessNoteRevisionMapper;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 引用业务说明时核对来源、修订和附件；撤下后仍能按原修订回看。
 */
class GovernanceNotesRecoveryTest {
    /**
     * 资料当前生命周期。
     */
    private final BusinessNoteMapper notes = mock(BusinessNoteMapper.class);

    /**
     * 不可变修订。
     */
    private final BusinessNoteRevisionMapper revisions = mock(BusinessNoteRevisionMapper.class);

    /**
     * 原件归属。
     */
    private final BusinessNoteReadMapper reads = mock(BusinessNoteReadMapper.class);

    /**
     * 隔离存储。
     */
    private final NoteAttachmentStorage storage = mock(NoteAttachmentStorage.class);

    /**
     * 实际引用核对。
     */
    private final GovernanceNotes service = new GovernanceNotes(notes, revisions, reads, storage);

    /**
     * 当前资料。
     */
    private final BusinessNotePO note = new BusinessNotePO();

    /**
     * 首次确认版本。
     */
    private final BusinessNoteRevisionPO revision = new BusinessNoteRevisionPO();
    /**
     * 正文和附件按修订保存，来源始终一致。
     */
    @BeforeEach
    void prepare() {
        note.setId(9L);
        note.setSourceId(7L);
        note.setState("ACTIVE");
        note.setRevision(1);
        revision.setId(30L);
        revision.setNoteId(9L);
        revision.setRevision(1);
        revision.setBody("站点规则");
        when(notes.selectById(9L)).thenReturn(note);
        when(notes.selectList(any())).thenReturn(List.of(note));
        when(revisions.selectById(30L)).thenReturn(revision);
        when(revisions.selectOne(any())).thenReturn(revision);
    }

    /**
     * 已撤下的说明不再参与新治理，原修订和当时的附件保留可追溯性。
     */
    @Test
    void keepsHistoricalAttachmentAfterWithdrawal() {
        var file = new NoteAttachmentPO();
        file.setId(41L);
        file.setName("说明.txt");
        file.setByteSize(2);
        file.setDigest("checksum");
        when(reads.attachments(30L)).thenReturn(List.of(file));
        when(reads.download(9L, 1, 41L)).thenReturn(file);
        when(storage.download(file)).thenReturn(new byte[] {1, 2});
        var current = service.active(7L).get(0);
        assertThat(current.files()).singleElement().satisfies(item -> assertThat(item.id())
                .isEqualTo(41L));
        service.reference(7L, current, "GOV_TASK_INPUT", "task");
        verify(reads).reference(9L, 30L, "GOV_TASK_INPUT", "task");

        note.setState("WITHDRAWN");
        assertThatThrownBy(() -> service.reference(7L, current, "GOV_TASK_INPUT", "next"))
                .hasMessageContaining("已变化");
        var original = service.revision(7L, 9L, 30L);
        assertThat(original).isEqualTo(current);
        assertThat(service.attachment(original, 41L)).containsExactly(1, 2);
        assertThatThrownBy(() -> service.attachment(original, 99L)).isInstanceOf(BizIllegalException.class);
        verify(storage).download(file);
    }

    /**
     * 编号属于其他来源、其他正文或已经删除时都必须停止引用。
     */
    @ParameterizedTest
    @ValueSource(strings = {"跨源", "跨资料", "删除", "修订丢失"})
    void rejectsUnownedRevision(String failure) {
        switch (failure) {
            case "跨源" -> note.setSourceId(8L);
            case "跨资料" -> revision.setNoteId(11L);
            case "删除" -> note.setState("DELETED");
            case "修订丢失" -> when(revisions.selectById(30L)).thenReturn(null);
            default -> throw new AssertionError(failure);
        }
        assertThatThrownBy(() -> service.revision(7L, 9L, 30L)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(storage);
        verify(reads, never()).reference(anyLong(), anyLong(), any(), any());
    }
}
