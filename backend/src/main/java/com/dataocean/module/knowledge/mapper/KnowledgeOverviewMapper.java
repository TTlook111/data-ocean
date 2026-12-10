package com.dataocean.module.knowledge.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.overview.OverviewPeriod.Window;
import com.dataocean.common.overview.OverviewSourceVO;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 按真实核实时间和固定运行题次读取知识发布活动。
 */
public interface KnowledgeOverviewMapper {

    /**
     * 时点按业务日期分桶，批次和验证异常分别聚合。
     */
    List<Volume> totals(
            @Param("source") Long source,
            @Param("start") LocalDateTime start,
            @Param("until") LocalDateTime until,
            @Param("asOf") LocalDateTime asOf,
            @Param("windows") List<Window> windows);

    /**
     * 分页核对实际发布批次或逐题验证异常，沿用原聚合截止时刻。
     */
    IPage<Activity> details(
            Page<Activity> page,
            @Param("source") Long source,
            @Param("start") LocalDateTime start,
            @Param("until") LocalDateTime until,
            @Param("asOf") LocalDateTime asOf,
            @Param("metric") String metric);

    /**
     * 统计来源仅返回后台能够显示的标签。
     */
    List<OverviewSourceVO> sources();

    /**
     * 用实际台账时钟固定读取窗口。
     */
    LocalDateTime now();

    /**
     * 每个桶的期间发生量。
     *
     * @param ordinal 业务窗口序号
     * @param published 已核实发布批次数
     * @param failed 验证明确未通过题次
     * @param errors 实际执行异常题次
     */
    record Volume(int ordinal, long published, long failed, long errors) {}

    /**
     * 可定位既有发布任务的贡献事实。
     *
     * @param id 批次编号或验证题次编号
     * @param sourceId 来源稳定编号
     * @param sourceName 来源展示名
     * @param taskId 原发布任务稳定编号
     * @param title 冻结文档标题
     * @param occurredAt 核实时刻或验证发起时刻
     * @param kind 统计分类
     * @param runId 原逐题验证轮次
     */
    record Activity(
            String id,
            long sourceId,
            String sourceName,
            long taskId,
            String title,
            LocalDateTime occurredAt,
            String kind,
            String runId) {}
}
