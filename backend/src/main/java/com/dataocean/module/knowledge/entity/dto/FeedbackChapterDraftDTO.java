package com.dataocean.module.knowledge.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 在反馈办理中显式确认的章节正文或治理依据。
 *
 * @param scopeVersion 进度区所见的已确认范围版本
 * @param documentRevisionId 打开编辑区时实际读取的原文修订
 * @param body 办理人核对后的正文，仅更新治理依据时为空
 * @param basisFingerprint 仅更新治理依据时确认的当前版本指纹
 */
public record FeedbackChapterDraftDTO(
        @Positive int scopeVersion,
        @NotBlank String documentRevisionId,
        @Size(max = 6000) String body,
        @Pattern(regexp = "[0-9a-f]{64}") String basisFingerprint,
        String documentId,
        @PositiveOrZero Integer chapterIndex) {

    /**
     * 单章节流程继续使用事项确认时的固定章节。
     */
    public FeedbackChapterDraftDTO(int scopeVersion, String revision, String body, String fingerprint) {
        this(scopeVersion, revision, body, fingerprint, null, null);
    }
}
