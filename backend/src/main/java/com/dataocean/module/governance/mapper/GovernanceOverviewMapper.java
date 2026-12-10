package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.overview.OverviewPeriod.Window;
import com.dataocean.common.overview.OverviewSourceVO;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 治理确认事件与复核区间用于趋势和相同口径的下钻。
 */
public interface GovernanceOverviewMapper {

    /**
     * 计算期间确认发生量和各分组结束前实际仍未核对的条目数。
     */
    List<Counts> totals(
            @Param("source") Long source,
            @Param("start") LocalDateTime start,
            @Param("until") LocalDateTime until,
            @Param("windows") List<Window> windows);

    /**
     * 对账使用同一历史条件，重复影响只显示一条业务条目。
     */
    IPage<DetailRow> details(
            Page<DetailRow> page,
            @Param("source") Long source,
            @Param("start") LocalDateTime start,
            @Param("until") LocalDateTime until,
            @Param("metric") String metric);

    /**
     * 看板只公开筛选所需的现有后台来源标签。
     */
    List<OverviewSourceVO> sources();

    /**
     * 汇总和下钻都使用平台台账的 UTC 时钟。
     */
    LocalDateTime now();

    /**
     * 分组统计的读投影。
     *
     * @param ordinal 窗口编号
     * @param tableConfirmed 表说明确认次数
     * @param fieldConfirmed 字段确认次数
     * @param relationConfirmed 关联确认次数
     * @param metricConfirmed 指标确认次数
     * @param pendingReview 期末去重的待核对条目数
     */
    record Counts(
            int ordinal,
            long tableConfirmed,
            long fieldConfirmed,
            long relationConfirmed,
            long metricConfirmed,
            long pendingReview) {}

    /**
     * 看板贡献记录，可定位原业务对象。
     *
     * @param id 事实或对象编号
     * @param sourceId 来源编号
     * @param sourceName 当前来源名称
     * @param objectId 表或视图的稳定编号
     * @param targetId 指标关联候选、字段或对象编号
     * @param kind 确认动作对象类型或进度
     * @param label 原结构名或业务名称
     * @param occurredAt 确认、复核进入或期末时刻
     */
    record DetailRow(
            String id,
            long sourceId,
            String sourceName,
            long objectId,
            long targetId,
            String kind,
            String label,
            LocalDateTime occurredAt) {}
}
