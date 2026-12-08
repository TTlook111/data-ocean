package com.dataocean.module.knowledge.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 在反馈办理中显式确认的章节草稿正文。
 */
public record FeedbackChapterDraftDTO(
        /** 进度区所见的已确认范围版本。 */
        @Positive int scopeVersion,
        /** 打开编辑区时实际读取的原文修订。 */
        @NotBlank String documentRevisionId,
        /** 办理人核对后的正文，章节及当前版本仍从已确认的范围取得。 */
        @NotBlank @Size(max = 6000) String body) {}
