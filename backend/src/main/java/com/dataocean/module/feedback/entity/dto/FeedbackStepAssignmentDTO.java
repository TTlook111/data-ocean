package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 为当前流程中已有的环节安排经办人。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FeedbackStepAssignmentDTO {

    /**
     * 调用者核对的事项并发版本。
     */
    @Positive
    private int expectedVersion;

    /**
     * 已存在且允许分派的环节编码。
     */
    @NotBlank
    private String step;

    /**
     * 具备该环节办理资格的账号编号。
     */
    @NotBlank
    private String handlerId;
}
