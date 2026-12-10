package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 确认或撤回一章知识修订。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FeedbackChapterRevisionDTO {

    /**
     * 事项所见的并发版本。
     */
    @Positive
    private int expectedVersion;

    /**
     * 受影响文档的稳定编号。
     */
    @NotBlank
    private String documentId;

    /**
     * 从零开始的章节位置。
     */
    @PositiveOrZero
    private int chapterIndex;

    /**
     * 本次确认对应的确切修订编号。
     */
    @NotBlank
    private String revisionId;
}
