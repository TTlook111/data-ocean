package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * @param expectedVersion 办理人看到的事项版本
 * @param documentId 当前选中的受影响文档
 * @param chapterIndex 从零开始的受影响章节
 * @param revisionId 本次确认或撤回确认所对应的确切修订
 */
public record FeedbackChapterRevisionDTO(
        @Positive int expectedVersion,
        @NotBlank String documentId,
        @PositiveOrZero int chapterIndex,
        @NotBlank String revisionId) {}
