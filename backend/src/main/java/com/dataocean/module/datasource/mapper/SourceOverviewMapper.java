package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.overview.OverviewPeriod.Window;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 接入统计与下钻使用同一来源、终态样本和待核实区间。
 */
public interface SourceOverviewMapper {

    /**
     * 期末存量从原始事实回看，不加总每日存量；耗时从原样本计算。
     */
    List<Totals> totals(
            @Param("source") Long source,
            @Param("start") LocalDateTime start,
            @Param("until") LocalDateTime until,
            @Param("windows") List<Window> windows);

    /**
     * 返回为所选计数或平均值作出贡献的行，待核实取区间截止状态。
     */
    IPage<DetailRow> details(
            Page<DetailRow> page,
            @Param("source") Long source,
            @Param("start") LocalDateTime start,
            @Param("until") LocalDateTime until,
            @Param("metric") String metric);

    /**
     * 使用保存采集台账的平台库时钟。
     */
    LocalDateTime now();

    /**
     * 区间统计的持久层投影。
     *
     * @param ordinal 对应的分组顺序
     * @param succeeded 成功任务次数
     * @param failed 失败任务次数
     * @param cancelled 已确认取消的任务次数
     * @param pending 期末待事实核实数量
     * @param averageCollectionSeconds 有执行时间的成功采集平均秒数
     */
    record Totals(
            int ordinal, long succeeded, long failed, long cancelled, long pending, Double averageCollectionSeconds) {}

    /**
     * 只读对账投影。
     *
     * @param id 任务 UUID 或变化 ID 的文本
     * @param sourceId 当前来源编号
     * @param sourceName 当前来源名称
     * @param taskNo 采集任务编号
     * @param kind 终态或待核实分类
     * @param occurredAt UTC 任务结束或变化发现时刻
     * @param durationSeconds 实际执行秒数
     */
    record DetailRow(
            String id,
            long sourceId,
            String sourceName,
            String taskNo,
            String kind,
            LocalDateTime occurredAt,
            Double durationSeconds) {}
}
