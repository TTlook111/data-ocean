package com.dataocean.module.knowledge.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 保存反馈办理中经核对的章正文或治理依据。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FeedbackChapterDraftDTO {

    /**
     * 进度区所见的确认范围版本。
     */
    @Positive
    private int scopeVersion;

    /**
     * 编辑时读取的原文修订。
     */
    @NotBlank
    private String documentRevisionId;

    /**
     * 核对后的正文，仅更新治理依据时为空。
     */
    @Size(max = 6000)
    private String body;

    /**
     * 只更新依据时确认的当前版本指纹。
     */
    @Pattern(regexp = "[0-9a-f]{64}")
    private String basisFingerprint;

    /**
     * 多章办理所选的文档编号，单章可沿用事项绑定。
     */
    private String documentId;

    /**
     * 从零开始的所选章节位置。
     */
    @PositiveOrZero
    private Integer chapterIndex;

    /**
     * 单章节流程继续沿用事项确认时的固定章节。
     */
    public FeedbackChapterDraftDTO(int scopeVersion, String revision, String body, String fingerprint) {
        this(scopeVersion, revision, body, fingerprint, null, null);
    }
}
