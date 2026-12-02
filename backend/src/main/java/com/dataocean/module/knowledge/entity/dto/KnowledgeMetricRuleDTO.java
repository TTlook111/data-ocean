package com.dataocean.module.knowledge.entity.dto;

import com.dataocean.module.governance.entity.dto.MetricFilterDTO;

import java.time.LocalDate;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 发布验算固定的治理指标、业务日期和等值条件。公式及单位来自确认修订。
 *
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeMetricRuleDTO {
    /**
     * 同源文档引用的稳定指标编号。
     */
    @Size(max = 20)
    private String metricId;

    /**
     * 首个业务日，包含当天。
     */
    private LocalDate fromDate;

    /**
     * 最后一个业务日，与首日相同表示单值。
     */
    private LocalDate toDate;

    /**
     * 额外业务范围，按稳定字段编号绑定原始值。
     */
    @Size(max = 8)
    private List<@NotNull @Valid MetricFilterDTO> filters;
}
