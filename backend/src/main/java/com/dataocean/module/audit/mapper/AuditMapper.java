package com.dataocean.module.audit.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.audit.entity.po.AuditPO;
import com.dataocean.module.audit.entity.query.AuditQuery;

import java.time.LocalDateTime;

import org.apache.ibatis.annotations.Param;

/**
 * 历史审计的持久化适配，业务状态和权限由所属服务核验。
 */
public interface AuditMapper extends BaseMapper<AuditPO> {

    /**
     * 核对本次命令与真实动作、目标是否已有对应成功审计。
     */
    default boolean recorded(long actor, String command, String action, String target) {
        return exists(Wrappers.<AuditPO>lambdaQuery()
                .eq(AuditPO::getActorUserId, actor)
                .eq(AuditPO::getCommandId, command)
                .eq(AuditPO::getActionCode, action)
                .eq(AuditPO::getTargetId, target)
                .eq(AuditPO::getOutcome, "SUCCESS"));
    }

    /**
     * 仅回读指定人员的成功审计，历史目标标识按接口原值精确匹配。
     */
    default AuditPO successfulUserAction(long auditId, long userId) {
        return selectOne(Wrappers.<AuditPO>lambdaQuery()
                .eq(AuditPO::getId, auditId)
                .apply("CAST(target_type AS BINARY) = {0}", "user")
                .apply("CAST(target_id AS BINARY) = {0}", Long.toString(userId))
                .apply("CAST(outcome AS BINARY) = {0}", "SUCCESS"));
    }

    /**
     * 在数据库中使用同一过滤范围完成排序、统计及分页。
     */
    Page<AuditPO> page(
            Page<AuditPO> page,
            @Param("q") AuditQuery query,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);
}
