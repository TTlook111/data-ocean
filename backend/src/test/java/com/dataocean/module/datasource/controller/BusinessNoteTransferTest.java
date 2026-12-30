package com.dataocean.module.datasource.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.datasource.entity.dto.BusinessNoteDTO;
import com.dataocean.module.datasource.service.BusinessNoteService;
import com.dataocean.module.datasource.service.BusinessNoteService.Attachment;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

/**
 * 验证上传部分不可读时整批停止，下载按修订返回原始文件且禁止缓存和内联。
 */
class BusinessNoteTransferTest {
    /**
     * 资料的提交和回读。
     */
    private final BusinessNoteService notes = mock(BusinessNoteService.class);

    /**
     * 正式附件入口。
     */
    private final BusinessNoteController controller = new BusinessNoteController(notes);
    /**
     * 只有确切旧修订的文件可下载，名称按附件协议编码。
     */
    @Test
    void downloadsOriginalWithNonCacheableHeaders() {
        var original = new byte[] {4, 5, 6};
        when(notes.download(7L, 2, 9L)).thenReturn(new Attachment("样本说明.md", original));
        var response = controller.download("7", 2, "9");
        var headers = response.getHeaders();
        assertThat(headers.getContentType()).isEqualTo(MediaType.APPLICATION_OCTET_STREAM);
        assertThat(headers.getContentDisposition().isAttachment()).isTrue();
        assertThat(headers.getContentDisposition().getFilename()).isEqualTo("样本说明.md");
        assertThat(headers.getContentLength()).isEqualTo(original.length);
        assertThat(headers.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(headers.getCacheControl()).contains("no-store");
        assertThat(response.getBody()).containsExactly(original);
    }

    /**
     * 超出数量时不读取任意部分，后一个原件故障时也不能提交前一个。
     */
    @Test
    void neverWritesPartialUpload() throws IOException {
        var input = new BusinessNoteDTO();
        var unavailable = mock(MultipartFile.class);
        assertThatThrownBy(() -> controller.create("id", input, Collections.nCopies(6, unavailable)))
                .isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(unavailable);
        when(unavailable.getBytes()).thenThrow(new IOException("internal"));
        var good = new MockMultipartFile("files", "sample.txt", "text/plain", new byte[] {1});
        assertThatThrownBy(() -> controller.create("id", input, List.of(good, unavailable)))
                .hasMessageContaining("重新选择")
                .hasMessageNotContaining("internal");
        verifyNoInteractions(notes);
    }
}
