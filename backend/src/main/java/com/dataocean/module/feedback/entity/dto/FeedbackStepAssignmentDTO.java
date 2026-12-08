package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;

/**
 * 分派已经存在的流程环节。
 */
public record FeedbackStepAssignmentDTO(
        /** 调用者实际核对的事项版本。 */
        @Positive int expectedVersion,
        /** 当前流程中可以安排的阶段。 */
        @NotBlank String step,
        /** 有资格接手该环节的账号编号。 */
        @NotBlank String handlerId) {}
