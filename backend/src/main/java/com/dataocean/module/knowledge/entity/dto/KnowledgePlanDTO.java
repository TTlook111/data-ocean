package com.dataocean.module.knowledge.entity.dto;

import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO.Fact;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import lombok.Data;

/**
 * 按业务目标规划当前来源的知识文档。
 */
@Data
public class KnowledgePlanDTO {

    /**
     * 可选的业务目标或代表性问题。
     */
    @Size(max = 300)
    private String goal;

    /**
     * 主动选中的同源治理确认，省略时读取本源有效确认。
     */
    @Size(max = 200)
    private List<@NotNull @Valid Fact> facts;
}
