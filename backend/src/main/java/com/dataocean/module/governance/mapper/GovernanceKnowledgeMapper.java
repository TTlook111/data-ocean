package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import org.apache.ibatis.annotations.Param;

/**
 * 只定位可能可引用的治理目标，业务资格由治理服务继续复核。
 */
public interface GovernanceKnowledgeMapper {

    /**
     * 当前确认记录的稳定目标。
     */
    record Ref(long objectId, String kind, long targetId) {}

    /**
     * 按数据源、类型及名称读取确认身份，关键字先于分页生效。
     */
    Page<Ref> confirmed(
            Page<Ref> page,
            @Param("source") long source,
            @Param("kind") String kind,
            @Param("object") Long object,
            @Param("keyword") String keyword);
}
