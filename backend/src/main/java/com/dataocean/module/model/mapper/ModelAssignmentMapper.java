package com.dataocean.module.model.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.module.model.entity.po.ModelAssignmentPO;

/**
 * 单表读取和更新节点的模型分配。
 */
public interface ModelAssignmentMapper extends BaseMapper<ModelAssignmentPO> {

    /**
     * 以已核对的版本更新模型选择，允许显式解除分配。
     */
    default int assign(String node, int version, Long modelId) {
        return update(Wrappers.<ModelAssignmentPO>lambdaUpdate()
                .eq(ModelAssignmentPO::getNodeCode, node)
                .eq(ModelAssignmentPO::getVersion, version)
                .set(ModelAssignmentPO::getModelId, modelId)
                .setIncrBy(ModelAssignmentPO::getVersion, 1));
    }
}
