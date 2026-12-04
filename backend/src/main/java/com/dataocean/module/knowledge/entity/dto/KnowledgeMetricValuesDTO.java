package com.dataocean.module.knowledge.entity.dto;

import java.time.LocalDate;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 独立期望和只读实测使用相同的逐日表示，分别存放在题目修订和运行结果。
 *
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeMetricValuesDTO {

    /**
     * 整组数值的准确单位，无单位为空字符串。
     */
    @Size(max = 80)
    private String unit;

    /**
     * 按固定窗口的日期顺序记录，每日一个明确状态。
     */
    @Size(max = 366)
    private List<@NotNull @Valid Point> points;

    /**
     * 保存日期的数值、SQL 空值或分组缺行，保留十进制原文。
     *
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Point {
        /**
         * 该点所属业务日。
         */
        private LocalDate date;

        /**
         * VALUE 为数值，NULL 为行存在但值为空，MISSING 为该日没有行。
         */
        @Size(max = 8)
        private String state;

        /**
         * 仅数值状态携带原始十进制文本。
         */
        @Size(max = 200)
        private String value;
    }
}
