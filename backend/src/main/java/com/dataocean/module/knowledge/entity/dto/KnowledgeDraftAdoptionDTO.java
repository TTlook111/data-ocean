package com.dataocean.module.knowledge.entity.dto;

import java.util.List;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import lombok.Data;

/**
 * 采纳原任务中经核对的知识章节建议。
 */
@Data
public class KnowledgeDraftAdoptionDTO {

    /**
     * 选中的建议序号，从零开始，已有文档可逐节采纳。
     */
    @NotEmpty
    @Size(max = 12)
    private List<@NotNull @PositiveOrZero Integer> changes;
}
