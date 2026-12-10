package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import lombok.Data;

/**
 * 记录外部修复的实际移交与接手结论。
 */
@Data
public class FeedbackHandoffDTO {

    /**
     * 办理人看到的事项版本。
     */
    @Positive
    private int expectedVersion;

    /**
     * 接手修复的团队。
     */
    @NotBlank
    @Size(max = 120)
    private String team;

    /**
     * 可回看的交接依据或外部工单。
     */
    @NotBlank
    @Size(max = 160)
    private String reference;

    /**
     * 接手团队是否已经确认。
     */
    private boolean accepted;
}
