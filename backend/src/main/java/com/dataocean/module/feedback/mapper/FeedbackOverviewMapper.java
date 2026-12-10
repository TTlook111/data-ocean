package com.dataocean.module.feedback.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.overview.OverviewPeriod.Window;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 汇总和下钻共用相同的反馈事实与期末状态区间。
 */
public interface FeedbackOverviewMapper {

    /**
     * Java 按业务日期切分区间，SQL 统一统计区间内的发生量和期末存量。
     */
    List<Totals> totals(
            @Param("sources") List<Long> sources,
            @Param("until") LocalDateTime until,
            @Param("windows") List<Window> windows);

    /**
     * 支持单个区间或全期间对账，区间存量使用同一个取截止状态条件。
     */
    IPage<DetailRow> details(
            Page<DetailRow> page,
            @Param("sources") List<Long> sources,
            @Param("start") LocalDateTime start,
            @Param("until") LocalDateTime until,
            @Param("kind") String kind);

    /**
     * 以平台库时钟统一截止时间与业务事件时间。
     */
    LocalDateTime now();

    /**
     * 单个区间统计，需要保留解决耗时累计值供跨期间加权。
     */
    record Totals(
            /**
             * 关联回业务日期的区间顺序。
             */
            int ordinal,
            /**
             * 新建事项数。
             */
            long added,
            /**
             * 实际解决结案次数。
             */
            long resolved,
            /**
             * 其他结案次数。
             */
            long otherClosed,
            /**
             * 合并次数。
             */
            long merged,
            /**
             * 截至区间末的未结事项数。
             */
            long openCount,
            /**
             * 截至区间末的待验证数，历史不足可为空。
             */
            Long awaiting,
            /**
             * 已解决事项的累计处理毫秒数。
             */
            long resolutionMillis) {}

    /**
     * 只读取对账所需的注册信息和事实时间。
     */
    record DetailRow(
            /**
             * 可定位事项的稳定编号。
             */
            long issueId,
            /**
             * 同一事项多次贡献的独立版本。
             */
            int issueVersion,
            /**
             * 来源的当前展示名。
             */
            String sourceName,
            /**
             * 创建、结案或进入期末分类的 UTC 时刻。
             */
            LocalDateTime occurredAt,
            /**
             * 进入统计的事件或状态编码。
             */
            String kind,
            /**
             * 解决耗时毫秒，非已解决分类为空。
             */
            Long resolutionMillis) {}
}
