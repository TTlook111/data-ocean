package com.dataocean.module.feedback.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 安排补充核查，明确是否需要在某个环节等待结论。
 */
public record FeedbackKnowledgeCheckDTO(
        /** 操作时已核对的反馈版本。 */
        @Positive int expectedVersion,
        /** 负责本次证据核查的账号。 */
        @NotBlank String handlerId,
        /** 核查对象和须提供的证据。 */
        @NotBlank @Size(max = 600) String scope,
        /** 指定环节须等待结论，为空仅作参考。 */
        @Size(max = 16) String requiredStep,
        /** 接续待办时使用服务器固定的范围和依赖。 */
        @Positive Integer replacesCheckId) {}
