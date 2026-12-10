package com.dataocean.module.dashboard.mapper;

import com.dataocean.common.overview.OverviewPeriod.Window;
import com.dataocean.common.overview.OverviewSourceVO;

import java.time.LocalDateTime;
import java.util.List;


/**
 * 读取平台时钟、后台来源标签和正式问数的统计贡献。
 */
public interface DashboardOverviewMapper {

    /**
     * 用平台库 UTC 时钟冻结本次总览。
     */
    LocalDateTime now();

    /**
     * 仅供具备全源模块统计权限的调用方列出已有后台来源。
     */
    List<OverviewSourceVO> sources();

    /**
     * 按授权来源和固定期间扫描一次，首次提交按互不重叠的趋势窗口归组。
     */
    List<Usage> usage(List<Long> sources, List<Window> windows, Window bounds, LocalDateTime asOf);

    /**
     * 同一个提交窗口内的请求及截至本次快照已交付的次数。
     *
     * @param ordinal 业务区间序号
     * @param requests 首次提交的正式请求数
     * @param delivered 同批请求的交付数
     */
    record Usage(int ordinal, long requests, long delivered) {}
}
