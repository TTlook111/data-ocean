package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 完成当前知识阶段所需的对象核对。
 */
public record FeedbackKnowledgeStepDTO(
        /** 调用者所见的事项并发版本。 */
        @Positive int expectedVersion,
        /** 治理确认后选择的受影响文档。 */
        String documentId,
        /** 从零开始选择受影响的具体章节。 */
        @PositiveOrZero Integer chapterIndex) {}
