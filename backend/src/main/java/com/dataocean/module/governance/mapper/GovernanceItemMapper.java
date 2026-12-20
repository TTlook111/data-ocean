package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.service.GovernanceTarget;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 稳定身份及当前治理定义与确认的指针。
 */
public interface GovernanceItemMapper extends BaseMapper<GovernanceItemPO> {

    /**
     * 按同源稳定目标批量定位文档实际引用的条目。
     */
    List<GovernanceItemPO> forKnowledge(@Param("source") long source, @Param("targets") List<GovernanceTarget> targets);
}
