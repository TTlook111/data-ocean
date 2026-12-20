package com.dataocean.module.governance.entity.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 指标的可执行口径，模型仅提出草稿，确认后随固定指标修订发布。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MetricRulesDTO {

    /**
     * NONE 表示无需默认业务日，BUSINESS_DAY 表示必须按指定业务日期列查询。
     */
    @Pattern(regexp = "NONE|BUSINESS_DAY")
    private String dateMode;

    /**
     * 业务日期的稳定 DATE 列编号，仅在 BUSINESS_DAY 时填写。
     */
    @Size(max = 20)
    private String dateFieldId;

    /**
     * 指标必需的等值条件，空数组表示已确认没有固定条件。
     */
    @Size(max = 8)
    private List<@Valid MetricFilterDTO> fixedFilters;

    /**
     * NONE 表示无计量单位，FIXED 使用统一单位，COLUMN 要求所有参与行的列值一致。
     */
    @Pattern(regexp = "NONE|FIXED|COLUMN")
    private String unitMode;

    /**
     * FIXED 模式下已确认的单位或币种。
     */
    @Size(max = 32)
    private String unit;

    /**
     * COLUMN 模式下保存计量单位或币种的稳定列编号。
     */
    @Size(max = 20)
    private String unitFieldId;

    /**
     * 指标计算前必须明确单一取值的字段。取值由本次问数决定。
     */
    @Size(max = 8)
    private List<String> requiredFilterFieldIds;

    /**
     * 允许分组的已确认字段编号。空集合仅允许整体聚合，缺省沿用旧版关联与粒度校验。
     */
    @Size(max = 30)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<String> dimensionFieldIds;

    /**
     * 明确的统计粒度说明，随指标确认修订保存。
     */
    @Size(max = 240)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String grain;

    /**
     * 旧修订未单列粒度和维度，不从名称推断授权。
     */
    public MetricRulesDTO(
            String dateMode,
            String dateFieldId,
            List<MetricFilterDTO> fixedFilters,
            String unitMode,
            String unit,
            String unitFieldId,
            List<String> requiredFilterFieldIds) {
        this(dateMode, dateFieldId, fixedFilters, unitMode, unit, unitFieldId, requiredFilterFieldIds, null, null);
    }

    /**
     * 为未限定查询维度的规则建立既有口径。
     */
    public MetricRulesDTO(
            String dateMode,
            String dateFieldId,
            List<MetricFilterDTO> fixedFilters,
            String unitMode,
            String unit,
            String unitFieldId) {
        this(dateMode, dateFieldId, fixedFilters, unitMode, unit, unitFieldId, null);
    }
}
