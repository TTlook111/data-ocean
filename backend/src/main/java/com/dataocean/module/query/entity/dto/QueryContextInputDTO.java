package com.dataocean.module.query.entity.dto;

import com.dataocean.module.query.service.QueryProtocol.ClarificationContext;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.ToString;

/**
 * 历史摘要与问题理解共用本轮提问、获准上下文和节点调用或回读身份。
 *
 * @param <T> 首次调用使用获准的配置，回读只使用原配置的修订标识
 */
@Data
@AllArgsConstructor
@ToString(onlyExplicitlyIncluded = true)
public class QueryContextInputDTO<T> {

    /**
     * 新派发使用有界调用许可，回读只验证原修订的非敏感信息。
     */
    private T model;

    /**
     * 当前用户问题。理解阶段可包含同轮已做的补充。
     */
    private String question;

    /**
     * 已重新核验使用资格的同源对话和查询接受时间。
     */
    private Memory memory;

    /**
     * 识别澄清短答时提供用户实际看到的问题。历史摘要和既有节点省略此值。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String clarification;

    /**
     * 只有补充理解需要原问，以核对本次答复是否消解其歧义。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String originalQuestion;

    /**
     * 只在补充已确认规模的名单时传入，其他调用与旧回读不包含此字段。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer memberCount;

    /**
     * 同一轮次已核实目标及此前答复，新请求才携带。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private ClarificationContext prior;

    /**
     * 来自冻结请求的协议版本，历史任务不追加指纹键。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer workflowVersion;
}
