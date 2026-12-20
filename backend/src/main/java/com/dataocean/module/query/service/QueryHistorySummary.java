package com.dataocean.module.query.service;

import com.dataocean.module.query.service.QueryProtocol.HistorySummary;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.SummaryDecision;

import java.util.HashSet;
import java.util.List;

/**
 * 将历史压缩为可追溯的原计划，模型只能选择来源编号。
 */
final class QueryHistorySummary {

    /**
     * 摘要回包最多保留五条经过核验的历史口径。
     */
    private static final int MAX_SELECTION = 5;

    /**
     * 规则只依赖本轮冻结的合规历史，无依赖或内部状态。
     */
    private QueryHistorySummary() {}

    /**
     * 历史编号由 Python 在获准记录内选择，平台只能回填原计划并移除历史正文。
     */
    static Memory input(Memory frozen, List<String> ids) {
        var available = frozen.earlier().stream().map(MemoryTurn::requestId).toList();
        if (ids == null || !available.containsAll(ids) || new HashSet<>(ids).size() != ids.size()) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        var earlier = frozen.earlier().stream()
                .filter(turn -> ids.contains(turn.requestId()))
                .map(QueryHistorySummary::planOnly)
                .toList();
        var plans = frozen.recent().stream()
                .filter(turn -> turn.plan() != null)
                .map(QueryHistorySummary::planOnly)
                .toList();
        return new Memory(frozen.timeAnchor(), plans, earlier);
    }

    /**
     * 摘要节点不读取历史原话、补充或已返回的业务数值。
     */
    private static MemoryTurn planOnly(MemoryTurn turn) {
        return new MemoryTurn(turn.requestId(), null, null, turn.plan());
    }

    /**
     * 只有提供的旧轮次可以被引用；格式失败使用确定性的旧计划摘要。
     */
    static SummaryDecision decide(Memory input, HistorySummary result) {
        var fallback = input.earlier().stream().map(MemoryTurn::requestId).toList();
        var ids = result == null ? null : result.requestIds();
        if (ids == null
                || ids.isEmpty()
                || ids.size() > MAX_SELECTION
                || new HashSet<>(ids).size() != ids.size()
                || !fallback.containsAll(ids)) {
            // 缺回执、越界来源或全无选择都回到已核验的历史条件。
            return new SummaryDecision(fallback, false);
        }
        return new SummaryDecision(fallback.stream().filter(ids::contains).toList(), true);
    }

    /**
     * 近期原话仍供理解使用，早期摘要只回填原有业务计划。
     */
    static Memory apply(Memory frozen, SummaryDecision decision) {
        return new Memory(
                frozen.timeAnchor(),
                frozen.recent(),
                frozen.earlier().stream()
                        .filter(turn -> decision.requestIds().contains(turn.requestId()))
                        .map(QueryHistorySummary::planOnly)
                        .toList());
    }
}
