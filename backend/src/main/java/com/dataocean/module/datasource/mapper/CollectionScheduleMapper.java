package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.module.datasource.entity.po.CollectionSchedulePO;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 更新各数据源的计划游标。
 */
public interface CollectionScheduleMapper extends BaseMapper<CollectionSchedulePO> {

    /**
     * 首次发布后使用来源的成功时间建立计划，后续发布保留已有游标。
     */
    int initialize(@Param("source") long source);

    /**
     * 按数据库时钟读取到期的已启用数据源。
     */
    List<Long> due();

    /**
     * 读取来源当前调度状态，缺少计划行时保留原有的零值游标。
     */
    ScheduleRow schedule(@Param("source") long source);

    /**
     * 数据源的调度状态及新鲜度起点。
     *
     * @param paused 是否暂停
     * @param anchor 周期锚点
     * @param lastCycle 已接收的最新周期
     * @param revision 调度修订
     * @param staleSince 连续采集失期的起点
     * @param freshnessFrom 当前范围开始计算新鲜度的时间
     */
    record ScheduleRow(
            boolean paused,
            LocalDateTime anchor,
            long lastCycle,
            int revision,
            LocalDateTime staleSince,
            LocalDateTime freshnessFrom) {}

    /**
     * 递增计划修订并重置该数据源的接收游标。
     */
    default int reset(long source) {
        return update(Wrappers.<CollectionSchedulePO>lambdaUpdate()
                .eq(CollectionSchedulePO::getSourceId, source)
                .setIncrBy(CollectionSchedulePO::getRevision, 1)
                .set(CollectionSchedulePO::getLastAdmittedCycleNo, 0L)
                .set(CollectionSchedulePO::getNextCheckAt, null)
                .setSql("anchor_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)"));
    }
}
