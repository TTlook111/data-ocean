package com.dataocean.common.overview;

import com.dataocean.common.PageQuery;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;

import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * 概览与下钻共用统计期间和数据源，下钻另用公共分页。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class OverviewQuery extends PageQuery {

    /**
     * 首个统计业务日，包含该日。
     */
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate fromDate;

    /**
     * 最后统计业务日，包含该日。
     */
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate toDate;

    /**
     * 解释日期的 IANA 时区，缺省为北京时间。
     */
    private String timeZone;

    /**
     * 当前有权查看的数据源编号，缺省汇总可见数据源。
     */
    private String sourceId;

    /**
     * 下钻的指标编码，汇总接口忽略此值。
     */
    private String metric;

    /**
     * 跨看板对账或下钻所依据的原概览截止时刻，缺省使用数据库当前时刻。
     */
    private Instant asOf;

    /**
     * 当前 HTTP 回读的内部状态，由服务端附加，外部查询参数不能绑定。
     */
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private transient OverviewRefresh.Check validation;

    /**
     * 在实际权限检查之前建立回读上下文，结束后释放。
     */
    void attach(OverviewRefresh.Check check) {
        validation = check;
    }

    /**
     * 原统计调用无需读取新增的验证资料。
     */
    public boolean usesRefreshValidation() {
        return validation != null;
    }

    /**
     * 已核对当前用户、业务权限和实际数据源范围后，确认是否可跳过聚合。
     */
    public boolean matchesSnapshot(OverviewPeriod period, long securityVersion, List<?> scope) {
        return validation.current(this, period, securityVersion, scope);
    }
}
