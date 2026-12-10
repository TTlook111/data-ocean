package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.datasource.entity.po.StructureChangePO;

import org.apache.ibatis.annotations.Param;

/**
 * 访问 ds_change 的单表处理状态。
 */
public interface StructureChangeRecordMapper extends BaseMapper<StructureChangePO> {

    /**
     * 登记比较发现的变化，用数据库时钟记录发现与初始更新时间。
     */
    int createComparison(StructureChangePO row);

    /**
     * 追加人工核实记录，核实时刻由平台库生成。
     */
    int appendReview(
            @Param("source") long source,
            @Param("change") long change,
            @Param("command") String command,
            @Param("actor") long actor,
            @Param("version") int version,
            @Param("decision") String decision,
            @Param("evidence") String evidence,
            @Param("observation") Long observation,
            @Param("object") Long object,
            @Param("revision") Long revision);

    /**
     * 仅在重读原身份成功时追加系统恢复证据。
     */
    int appendRestore(
            @Param("source") long source,
            @Param("change") long change,
            @Param("version") int version,
            @Param("observation") long observation);
}
