package com.dataocean.common.overview;

import com.dataocean.common.result.Result;
import com.dataocean.common.security.UserContext;
import com.dataocean.infrastructure.Fingerprints;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * 每次先执行原有权限和范围核对，再确认是否可继续显示调用者已读取的统计快照。
 */
@Component
@RequiredArgsConstructor
public class OverviewRefresh {

    /**
     * 显式参与条件回读的客户端以同一请求头发送、接收快照凭据。
     */
    public static final String HEADER = "X-Overview-Validation";

    /**
     * 只解析有界的服务器时刻和摘要，其他值按首次读取处理。
     */
    private static final Pattern TOKEN = Pattern.compile("[0-9]{13}\\.[0-9a-f]{64}");

    /**
     * 含今天的看板允许在一个短窗口内复用统计。
     */
    private static final long LIVE_MILLIS = 15_000;

    /**
     * 部分账号提前读取实时数据，错开多人打开后同步到期的统计。
     */
    private static final long LIVE_OFFSET_MILLIS = 3_000;

    /**
     * 历史截止区间仍需周期性吸收补录事实。
     */
    private static final long HISTORY_MILLIS = 60_000;

    /**
     * 固定截止时刻定期重读同一快照，更高频的请求继续核对权限。
     */
    private static final long SNAPSHOT_MILLIS = 120_000;

    /**
     * 复用应用现有受控签名，服务端不保存跨请求统计结果。
     */
    private final Fingerprints fingerprints;

    /**
     * 旧调用继续读取完整结果。条件调用成功时用空业务数据确认此前的快照。
     */
    public <T> ResponseEntity<Result<T>> read(String view, OverviewQuery query, String token, Supplier<T> load) {
        if (token == null) {
            // 无凭据协议的内部和原接口调用自行选择读取。
            return ResponseEntity.ok(Result.success(load.get()));
        }
        var check = new Check(fingerprints, view, UserContext.getUser(), token, System.currentTimeMillis());
        query.attach(check);
        try {
            // 统计服务必须先走完自身权限和来源检查，才能生成确认凭据。
            T data = load.get();
            var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
            if (check.token() != null) {
                // 只有实际完成了当前权威范围核对，才交付条件凭据。
                response.header(HEADER, check.token());
            }
            return response.body(Result.success(data));
        } finally {
            // 查询对象仅在这次调用期间携带条件回读状态。
            query.attach(null);
        }
    }

    /**
     * 本次读取使用的权限与快照签名上下文。
     */
    static final class Check {

        /**
         * 生成应用签名。
         */
        private final Fingerprints fingerprints;

        /**
         * 唯一区分汇总和对应下钻的接口用途。
         */
        private final String view;

        /**
         * 与当前认证主体绑定。
         */
        private final long user;

        /**
         * 发起者已读取结果的凭据，或首次读取标记。
         */
        private final String known;

        /**
         * 本次条件检查的服务器时间。
         */
        private final long now;

        /**
         * 本次返回的凭据，短路时沿用原时间。
         */
        private String issued;

        /**
         * 固定同一次请求的签名输入与时间。
         */
        Check(Fingerprints fingerprints, String view, long user, String known, long now) {
            this.fingerprints = fingerprints;
            this.view = view;
            this.user = user;
            this.known = known;
            this.now = now;
        }

        /**
         * 只有仍在对应刷新周期、当前权限和数据源范围完全一致的凭据可以继续使用。
         */
        boolean current(OverviewQuery query, OverviewPeriod period, long securityVersion, List<?> scope) {
            var filters = Arrays.asList(
                    period.fromDate(),
                    period.toDate(),
                    period.zone().getId(),
                    query.getAsOf(),
                    query.getSourceId(),
                    query.getMetric(),
                    query.getPageNum(),
                    query.getPageSize());
            if (TOKEN.matcher(known).matches()) {
                // 凭据不因核对而延期，后台数据仍按各区间的周期重新读取。
                long original = Long.parseLong(known.substring(0, 13));
                long age = now - original;
                if (age >= 0
                        && age < interval(query, period)
                        && MessageDigest.isEqual(
                                known.getBytes(StandardCharsets.US_ASCII),
                                sign(original, securityVersion, filters, scope).getBytes(StandardCharsets.US_ASCII))) {
                    issued = known;
                    return true;
                }
            }
            // 手动刷新、超过数据读取周期以及权限或来源变化均重新计算。
            issued = sign(now, securityVersion, filters, scope);
            return false;
        }

        /**
         * 在范围核对后得到确认或新签发的凭据。
         */
        String token() {
            return issued;
        }

        /**
         * 按当前业务日判断历史区间，固定截止时刻优先。
         */
        private long interval(OverviewQuery query, OverviewPeriod period) {
            if (query.getAsOf() != null) {
                // 时间窗口由原下钻截止点决定。
                return SNAPSHOT_MILLIS;
            }
            return period.toDate()
                            .isBefore(Instant.ofEpochMilli(now)
                                    .atZone(period.zone())
                                    .toLocalDate())
                    ? HISTORY_MILLIS
                    : LIVE_MILLIS - Math.floorMod(user, 2) * LIVE_OFFSET_MILLIS;
        }

        /**
         * 凭据只绑定统计条件和权威权限事实，原结果从不进入签名。
         */
        private String sign(long time, long securityVersion, List<?> filters, List<?> scope) {
            var digest = fingerprints.command(
                    "overview.validation", view, List.of(time, user, securityVersion, filters, scope));
            return time + "." + HexFormat.of().formatHex(digest);
        }
    }
}
