package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.Positive;

/**
 * 治理修订后固定影响清单所需的事项版本。
 */
public record FeedbackKnowledgeStepDTO(
        /** 调用者所见的事项并发版本。 */
        @Positive int expectedVersion) {}
