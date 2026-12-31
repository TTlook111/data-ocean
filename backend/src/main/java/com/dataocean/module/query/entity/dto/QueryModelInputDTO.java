package com.dataocean.module.query.entity.dto;

import com.dataocean.module.query.service.QueryProtocol.Changes;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.QueryGoal;
import com.dataocean.module.query.service.QueryProtocol.RequestedTerm;
import com.dataocean.module.query.service.QueryProtocol.SelectionReview;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * 规划与复核的原输入，模型字段使用调用配置或同修订的回读标识。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class QueryModelInputDTO<M> {

    /**
     * 调用所固定的受控模型配置及许可。
     */
    @ToString.Exclude
    private M model;

    /**
     * 当前轮次使用的业务问题。
     */
    private String question;

    /**
     * 按当前权限可见的正式知识证据。
     */
    private List<QueryEvidenceSnippetDTO> evidence;

    /**
     * 该轮使用的当前可执行输出规则。
     */
    private List<String> rules;

    /**
     * 独立复核所使用的结构化计划。
     */
    private Plan plan;

    /**
     * 经过权限核对的同源历史上下文。
     */
    private Memory memory;

    /**
     * 检索前提取的用户条件，供规划区分发布固定口径。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<RequestedTerm> requestedTerms;

    /**
     * Java 核对后的实际范围和排除理由，仅随独立语义复核发送。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private SelectionReview selection;

    /**
     * 规划、参数修正和语义复核共用的原话目标，省略时兼容已有检查点的输入指纹。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private QueryGoal goal;

    /**
     * 补充理解已经核实本轮问题的明确缺项，不应按同一条件继续询问。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean resolvedClarification;

    /**
     * 复核时与计划独立比较的时间和交付要求。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Changes changes;
}
