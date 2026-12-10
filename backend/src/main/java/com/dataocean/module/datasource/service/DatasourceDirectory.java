package com.dataocean.module.datasource.service;

import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 为已完成业务授权的调用方提供数据源公开标识和状态。
 */
public interface DatasourceDirectory {

    /**
     * 按稳定来源编号读取名称和当前生命周期。
     */
    SourceSummary source(long id);

    /**
     * 分页查找当前可以用于访问配置的数据源。
     */
    PageVO<SourceSummary> enabledSources(String keyword, PageQuery query);

    /**
     * 权限、目录和审批工作区可以共享的最小数据源事实。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    class SourceSummary {
        /**
         * 源端业务标识对应的平台稳定编号。
         */
        private Long id;

        /**
         * 当前可披露的数据源名称。
         */
        private String name;

        /**
         * 是否还能用于新的访问或处理流程。
         */
        private String lifecycle;
    }
}
