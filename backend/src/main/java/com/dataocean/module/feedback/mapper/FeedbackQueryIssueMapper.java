package com.dataocean.module.feedback.mapper;

import java.time.LocalDateTime;
import java.util.List;


/**
 * 自动来源只记录原问关系，根据确切失效状态回看证据。
 */
public interface FeedbackQueryIssueMapper {

    /**
     * 后台先拿受控状态和定位字段，原话另由问数核权。
     */
    record Incident(
            String requestId,
            String state,
            String phase,
            String diagnostic,
            String executionState,
            LocalDateTime failedAt) {}

    /**
     * 同一原问的自动来源只建立一次证据关联。
     */
    Long linkedIssue(String request);

    /**
     * 已能确认的开放缺口共用责任，新增证据才推进事项版本。
     */
    void intake(long source, String origin, String request, String direction, String gap);

    /**
     * 未判明同一缺口和每次技术失败分别按本轮原问定位。
     */
    Long atRequest(String origin, String request);

    /**
     * 分派、处理中的缺口继续接收同范围线索，结案后可生成下一事项。
     */
    Long openGap(long source, String key);

    /**
     * 绑定正式原问，动作、回执与该关联在同一事务提交。
     */
    void link(String request, long issue);

    /**
     * 基础诊断从当前原问状态读取，最多显示最近 20 条。
     */
    List<Incident> incidents(long issue);
}
