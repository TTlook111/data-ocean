package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.module.governance.entity.po.GovernanceGenerationPO;

/**
 * 一次持久接收的表说明生成任务。
 */
public interface GovernanceGenerationMapper extends BaseMapper<GovernanceGenerationPO> {

    /**
     * 记录当前执行代次已取得模型调用许可，使用平台库时钟。
     */
    default int markModelStarted(String request, int runVersion) {
        return update(Wrappers.<GovernanceGenerationPO>lambdaUpdate()
                .eq(GovernanceGenerationPO::getRequestId, request)
                .eq(GovernanceGenerationPO::getRunVersion, runVersion)
                .isNull(GovernanceGenerationPO::getModelStartedAt)
                .setSql("model_started_at=UTC_TIMESTAMP(3)"));
    }
}
