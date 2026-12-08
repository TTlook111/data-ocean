package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * @param expectedVersion 办理人看到的事项版本
 * @param team 接手修复的团队
 * @param reference 可核对的交接依据或工单
 * @param accepted 接手方已经确认
 */
public record FeedbackHandoffDTO(
        @Positive int expectedVersion,
        @NotBlank @Size(max = 120) String team,
        @NotBlank @Size(max = 160) String reference,
        boolean accepted) {}
