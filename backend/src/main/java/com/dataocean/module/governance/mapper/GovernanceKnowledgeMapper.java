package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 定位治理目标与当前可用修订，目录及固定版本由治理服务继续复核。
 */
public interface GovernanceKnowledgeMapper {

    /**
     * 在同一读视图里重新核对实际使用限制、影响和缺口，返回仍可引用的当前修订。
     */
    List<GovernanceRevisionPO> availableRevisions(@Param("source") long source, @Param("items") List<Long> items);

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
