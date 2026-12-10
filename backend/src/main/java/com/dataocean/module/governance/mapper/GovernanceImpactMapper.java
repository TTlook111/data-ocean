package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.governance.entity.po.GovernanceImpactPO;
import com.dataocean.module.governance.service.GovernanceKnowledgeProgress.Target;

import java.util.List;


/**
 * 每个来源变化对应条目的实际办理事实。
 */
public interface GovernanceImpactMapper extends BaseMapper<GovernanceImpactPO> {

    /**
     * 来源复核完成后仍在等待知识处理的实际目标。
     */
    List<Target> pendingKnowledge(long source);
}
