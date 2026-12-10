package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import lombok.Data;

/**
 * 安排补充核查，并指定需要等待核查的环节。
 */
@Data
public class FeedbackKnowledgeCheckDTO {

    /**
     * 操作时已核对的事项版本。
     */
    @Positive
    private int expectedVersion;

    /**
     * 负责证据核查的账号编号。
     */
    @NotBlank
    private String handlerId;

    /**
     * 核查对象以及需要提交的证据。
     */
    @NotBlank
    @Size(max = 600)
    private String scope;

    /**
     * 须等待结论的环节，缺省时仅供参考。
     */
    @Size(max = 16)
    private String requiredStep;

    /**
     * 待接续的核查编号，实际范围沿用服务端保存的原安排。
     */
    @Positive
    private Integer replacesCheckId;
}
