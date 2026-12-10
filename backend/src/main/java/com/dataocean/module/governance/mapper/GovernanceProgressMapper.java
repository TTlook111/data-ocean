package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.governance.mapper.GovernanceOverviewMapper.DetailRow;

import java.time.LocalDateTime;

import org.apache.ibatis.annotations.Param;

/**
 * 用期末当时的目录、范围和业务修订复算对象进度。
 */
public interface GovernanceProgressMapper {

    /**
     * 只在所选期末重建对象进度，环图不累计各日的对象。
     */
    Progress total(@Param("source") Long source, @Param("until") LocalDateTime until);

    /**
     * 环图对象明细使用完全相同的期末分类。
     */
    IPage<DetailRow> details(
            Page<DetailRow> page,
            @Param("source") Long source,
            @Param("until") LocalDateTime until,
            @Param("metric") String metric);

    /**
     * 期末治理进度环图的三类计数。
     *
     * @param complete 已治理的对象数
     * @param inProgress 治理中的对象数
     * @param unstarted 待治理的对象数
     */
    record Progress(long complete, long inProgress, long unstarted) {}
}
