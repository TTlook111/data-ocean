package com.dataocean.module.datasource.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.datasource.entity.po.NoteAttachmentPO;
import com.dataocean.module.datasource.mapper.NoteAttachmentCleanupMapper;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 清理器只接收已经预留且超时的原件，不清理正在提交的修订。
 */
class UploadReservationTest {

    /**
     * 模拟上传期间预留过期，清理后迟到提交必须失败。
     */
    @Test
    void rejectsOriginalAfterReservationWasReclaimed() {
        var records = mock(NoteAttachmentCleanupMapper.class);
        var storage = mock(NoteAttachmentStorage.class);
        var cleanup = new NoteAttachmentCleanup(records, storage);
        var file = new NoteAttachmentPO();
        file.setObjectBucket("fixture");
        file.setObjectKey("sample");
        when(storage.configuredBucket()).thenReturn("fixture");
        when(records.next("fixture")).thenReturn("sample", null);
        cleanup.reserveUploads(List.of(file));
        cleanup.cleanNext();
        cleanup.cleanNext();

        assertThatThrownBy(() -> cleanup.lockUpload(file)).isInstanceOf(BizIllegalException.class);
        var order = inOrder(records, storage);
        order.verify(records).reserveUpload("fixture", "sample");
        order.verify(storage).delete("fixture", "sample");
        order.verify(records).complete("fixture", "sample");
    }

    /**
     * 原件写入成功后关闭预留，资料删除只排队而不在当前事务操作存储。
     */
    @Test
    void releasesCompletedUploadBeforeQueuingDeletedNote() {
        var records = mock(NoteAttachmentCleanupMapper.class);
        var storage = mock(NoteAttachmentStorage.class);
        var cleanup = new NoteAttachmentCleanup(records, storage);
        var file = new NoteAttachmentPO();
        file.setObjectBucket("fixture");
        file.setObjectKey("saved");
        when(records.lockUpload("fixture", "saved")).thenReturn("saved");
        cleanup.lockUpload(file);
        cleanup.completeUploads(List.of(file));
        cleanup.queueDeletion(12L);
        verify(records).complete("fixture", "saved");
        verify(records).queueNote(12L);
        verifyNoInteractions(storage);
    }
}
