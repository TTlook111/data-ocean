package com.dataocean.module.knowledge.entity.dto;

import jakarta.validation.constraints.NotBlank;

import lombok.Data;

/**
 * 按已确认的知识修订发起标准题建议。
 */
@Data
public class KnowledgeTestSuggestionDTO {

    /**
     * 所属来源内的文档编号。
     */
    @NotBlank
    private String documentId;

    /**
     * 页面实际显示的已确认文档修订。
     */
    @NotBlank
    private String documentRevisionId;
}
