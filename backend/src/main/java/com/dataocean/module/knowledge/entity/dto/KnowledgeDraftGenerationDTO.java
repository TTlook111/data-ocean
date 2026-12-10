package com.dataocean.module.knowledge.entity.dto;

import java.util.List;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import lombok.Data;

/**
 * 请求生成已经核对业务用途与依据范围的单篇文档。
 */
@Data
public class KnowledgeDraftGenerationDTO {

    /**
     * 原规划的建议序号，从零开始。
     */
    @NotNull
    @PositiveOrZero
    private Integer suggestionIndex;

    /**
     * 经核对的文档名称。
     */
    @NotBlank
    @Size(max = 120)
    private String title;

    /**
     * 本次整理的业务用途。
     */
    @NotBlank
    @Size(max = 400)
    private String purpose;

    /**
     * 主动采用的规划依据序号，必要依赖由服务扩展。
     */
    @NotEmpty
    @Size(max = 24)
    private List<@NotNull @Positive Integer> basis;
}
