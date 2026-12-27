package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.datasource.entity.po.SnapshotObservationPO;

import org.apache.ibatis.annotations.Param;

/**
 * 记录候选快照中实际观测的结构及其核实关联的单表访问。
 */
public interface SnapshotObservationMapper extends BaseMapper<SnapshotObservationPO> {

    /**
     * 为单次快照的对象记录物理索引的实际读取能力，随候选事务一起持久化。
     */
    void recordIndexes(
            @Param("row") SnapshotObservationPO row, @Param("status") String status, @Param("reason") String reason);
}
