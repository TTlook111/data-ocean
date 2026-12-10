package com.dataocean.module.model.mapper;

import com.dataocean.common.overview.OverviewPeriod.Window;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 从诊断共用的全站调用回执读取平台时钟、窗口统计和模型用量。
 */
public interface ModelCallOverviewMapper {

    /**
     * 使用平台库 UTC 毫秒时钟冻结汇总与明细的边界。
     */
    LocalDateTime now();

    /**
     * 逐窗口聚合，不以零代替缺失的 Token 回执。
     */
    List<Usage> usage(@Param("windows") List<Window> windows);

    /**
     * 跨配置修订汇总实际回执，用区间内最新的同配置快照展示名称。
     */
    List<ModelUsage> ranking(@Param("window") Window window);

    /**
     * 只用于同一统计窗口内的数据库投影。
     *
     * @param ordinal 聚合窗口序号
     * @param input 已知输入 Token 之和
     * @param output 已知输出 Token 之和
     * @param succeeded 成功回执数
     * @param failed 已知失败回执数
     * @param uncertain 结果待核查回执数
     * @param calls 调用回执总数
     * @param completeUsage 输入与输出均有回执的次数
     */
    record Usage(
            int ordinal,
            Long input,
            Long output,
            long succeeded,
            long failed,
            long uncertain,
            long calls,
            long completeUsage) {}

    /**
     * 按配置标识汇总的已知用量。
     *
     * @param id 配置编号或历史实际模型标识
     * @param name 所选期间最新的已知用量快照名称
     * @param tokens 已知输入及输出 Token 合计
     */
    record ModelUsage(String id, String name, long tokens) {}
}
