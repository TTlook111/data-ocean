package com.dataocean.module.access.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.module.access.entity.po.AccessRequestItemPO;

/**
 * 访问申请子项。
 */
public interface AccessRequestItemMapper extends BaseMapper<AccessRequestItemPO> {

    /**
     * 统计当前来源交接仍待办理的申请子项。
     */
    default long countPending(long source) {
        return selectCount(Wrappers.<AccessRequestItemPO>lambdaQuery()
                .eq(AccessRequestItemPO::getSourceId, source)
                .eq(AccessRequestItemPO::getState, "PENDING"));
    }
}
