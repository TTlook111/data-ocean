package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.datasource.entity.po.CapabilityCheckPO;
import com.dataocean.module.datasource.mapper.DatasourceMapper.CheckRow;

import org.apache.ibatis.annotations.Param;

/**
 * 访问 ds_capability_check 的单表处理状态。
 */
public interface CapabilityCheckRecordMapper extends BaseMapper<CapabilityCheckPO> {

    /**
     * 绑定平台生成的报告和摘要，使用数据库时钟生成五分钟效期。
     */
    int create(
            @Param("row") CapabilityCheckPO row,
            @Param("actor") long actor,
            @Param("version") Integer version,
            @Param("connection") byte[] connection,
            @Param("credential") byte[] credential,
            @Param("adapterVersion") String adapterVersion,
            @Param("policyVersion") String policyVersion,
            @Param("detectedVersion") String detectedVersion,
            @Param("verified") String verified,
            @Param("coverage") String coverage,
            @Param("results") String results,
            @Param("safety") String safety,
            @Param("business") String business);

    /**
     * 按数据库时钟判断报告效期，并读取应用核对所需的绑定证据。
     */
    CheckRow evidence(@Param("id") long id);
}
