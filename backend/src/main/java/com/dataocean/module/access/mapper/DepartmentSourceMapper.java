package com.dataocean.module.access.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.module.access.entity.po.DepartmentSourcePO;

/**
 * 访问部门初始来源配置。
 */
public interface DepartmentSourceMapper extends BaseMapper<DepartmentSourcePO> {

    /**
     * 判断部门是否还有未结束的初始来源配置，供归档校验使用。
     */
    default boolean hasActiveForDepartment(long department) {
        return exists(Wrappers.<DepartmentSourcePO>lambdaQuery()
                .eq(DepartmentSourcePO::getDepartmentId, department)
                .isNull(DepartmentSourcePO::getEndedAt));
    }

    /**
     * 统计退役来源所影响的未结束部门配置。
     */
    default long countActiveForSource(long source) {
        return selectCount(Wrappers.<DepartmentSourcePO>lambdaQuery()
                .eq(DepartmentSourcePO::getSourceId, source)
                .isNull(DepartmentSourcePO::getEndedAt));
    }
}
