package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.module.datasource.service.GovernanceNotes;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 单一存储异常不能抹掉其它已授权证据，也不能绕过权限。
 */
class GovernanceGenerationTasksTest {
    /**
     * 只将读到的原件加入本次模型入口，同时保留裁剪原因。
     */
    @Test
    void skipsOnlyUnavailableFiles() {
        var notes = mock(GovernanceNotes.class);
        var files = List.of(new GovernanceNotes.File(2, "a.txt", "a", 1), new GovernanceNotes.File(3, "b.txt", "b", 1));
        var note = new GovernanceNotes.Note(1, 2, 1, "任务", "已核对的正文", files);
        when(notes.attachment(note, 2)).thenThrow(new BizIllegalException(ErrorCode.DEPENDENCY_UNAVAILABLE, "不可用"));
        when(notes.attachment(note, 3)).thenReturn(new byte[] {1});
        var limits = new ArrayList<String>();
        var result = GovernanceGenerationTasks.readAttachments(notes, List.of(note), limits);
        assertThat(limits).containsExactly("ATTACHMENT_UNAVAILABLE");
        assertThat(result.get(0).body()).isEqualTo(note.body());
        assertThat(result.get(0).attachments()).singleElement().satisfies(file -> assertThat(file.id())
                .isEqualTo("3"));
        when(notes.attachment(note, 3)).thenThrow(BizIllegalException.denied());
        assertThatThrownBy(() -> GovernanceGenerationTasks.readAttachments(notes, List.of(note), limits))
                .isInstanceOf(BizIllegalException.class);
    }
}
