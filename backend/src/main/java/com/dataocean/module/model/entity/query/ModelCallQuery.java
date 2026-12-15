package com.dataocean.module.model.entity.query;

import com.dataocean.common.overview.OverviewQuery;

import jakarta.validation.constraints.Size;

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 调用记录复用概览的日期、截止时刻和状态分类，名称与节点仅用于明细。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class ModelCallQuery extends OverviewQuery {

    /**
     * 按当次配置名称或实际模型标识搜索，不读取凭据和请求内容。
     */
    @Size(max = 120)
    private String keyword;

    /**
     * 调用发生时的业务节点编码。
     */
    @Size(max = 40)
    private String nodeCode;
}
