package com.dataocean.module.knowledge.entity.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import lombok.Data;

/**
 * 采纳原任务中实际展示的一道标准题建议。
 */
@Data
public class KnowledgeTestSuggestionAdoptionDTO {

    /**
     * 建议在原结果中的零起始序号。
     */
    @NotNull
    @PositiveOrZero
    private Integer index;
}
