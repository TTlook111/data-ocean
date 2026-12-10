package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.Positive;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 治理修订确认后，按事项版本固定受影响范围。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FeedbackKnowledgeStepDTO {

    /**
     * 调用者看到的事项并发版本。
     */
    @Positive
    private int expectedVersion;
}
