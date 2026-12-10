package com.dataocean.module.knowledge.mapper;

import com.dataocean.common.overview.OverviewPeriod.Window;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 用正式入口事件和可证明的状态时段重建知识期末存量。
 */
public interface KnowledgeOverviewStateMapper {

    /**
     * 发布、回退及撤下共同决定所选时刻的实际绑定。暂停保留自己独立的时间区间。
     */
    List<State> states(
            @Param("source") Long source, @Param("until") LocalDateTime until, @Param("windows") List<Window> windows);

    /**
     * 只在结构和治理事实都能证明与当前权威读取相同时回放旧绑定的内容门禁。
     */
    List<Basis> basis(@Param("source") Long source);

    /**
     * 每个分组真实有效的文档及独立维护状态。
     *
     * @param ordinal 业务窗口序号
     * @param sourceId 来源
     * @param sourceName 当前来源标签
     * @param documentId 稳定文档
     * @param bindingId 截止点的正式绑定
     * @param revisionId 当时实际生效的文档修订
     * @param title 绑定冻结标题
     * @param verified 实际入口与索引代次均已核实
     * @param paused 此范围有仍在生效的暂停
     * @param updating 已存在较新的保存修订
     * @param forbidden 真实治理限制适用
     * @param modelEnabled 可证实的时点模型状态，历史缺失时为空
     */
    record State(
            int ordinal,
            long sourceId,
            String sourceName,
            long documentId,
            long bindingId,
            long revisionId,
            String title,
            boolean verified,
            boolean paused,
            boolean updating,
            boolean forbidden,
            Boolean modelEnabled) {}

    /**
     * 当前治理及结构读取可支持的最早保守时点。
     *
     * @param sourceId 事实所属来源
     * @param changedAt 当前来源及治理事实最近变动时刻
     */
    record Basis(long sourceId, LocalDateTime changedAt) {}
}
