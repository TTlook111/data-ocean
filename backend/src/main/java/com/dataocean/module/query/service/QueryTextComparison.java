package com.dataocean.module.query.service;

import com.dataocean.module.datasource.source.SourceJdbc;
import com.dataocean.module.datasource.source.SourceJdbc.TextPair;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Intent;
import com.dataocean.module.query.service.QueryProtocol.RequestedTerm;
import com.dataocean.module.query.service.QuerySql.ValueComparison;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 按需核验源端文本等值。每个物理列首次遇到名单值时，将同列的其余比较放入同一次查询。
 */
final class QueryTextComparison implements ValueComparison {
    /**
     * 目录世代和连接修订都相同才可复用源端结论。
     */
    private record Column(long source, long configuration, long object, long generation, Field field) {}

    /**
     * 此次编译独占的比较结果，不在用户、请求或来源之间共享。
     */
    private final Map<Column, Map<TextPair, Boolean>> cache = new HashMap<>();

    /**
     * 由问数执行器提供已核权的只读连接。
     */
    private final QueryJdbc jdbc;

    /**
     * 每批外发前后均核实原发起人的当前权限。
     */
    private final Runnable verify;

    /**
     * 只从统一意图取原话中的名单，不把模型自行提议的筛选扩充为成员。
     */
    private final List<String> members;

    /**
     * 只对完整、有限且同一范围的成员集合做合并优化，其余比较按需处理。
     */
    QueryTextComparison(QueryJdbc jdbc, Runnable verify, Intent intent) {
        this.jdbc = jdbc;
        this.verify = verify;
        var count =
                intent == null || intent.goal() == null ? null : intent.goal().memberCount();
        var values = count == null || intent.conditions() == null
                ? List.<String>of()
                : intent.conditions().stream()
                        .filter(term -> "INCLUDE".equals(term.mode()) && !"REMOVE".equals(term.action()))
                        .map(RequestedTerm::value)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
        members = count != null && count <= 8 && values.size() == count ? values : List.of();
    }

    /**
     * 日期和数值已经按源列类型绑定。文本只在源库判定相同后才归并。
     */
    @Override
    public boolean same(Basis basis, Field field, Object first, Object second) {
        if (Objects.equals(first, second)) {
            return true;
        }
        if (!(first instanceof String left) || !(second instanceof String right)) {
            return false;
        }
        var table = basis.tables().get(field.table()).entry();
        var source = basis.source();
        var column = new Column(source.id(), source.configurationId(), table.id(), table.generation(), field);
        var known = cache.computeIfAbsent(column, ignored -> new HashMap<>());
        var pair = new TextPair(left, right);
        if (!known.containsKey(pair)) {
            // 只按当前正式片段的列和取值生成参数。没有缓存时也不跳过授权。
            var pairs = batch(basis, field, left, right, known);
            verify.run();
            try {
                known.putAll(jdbc.compareText(basis, field, pairs, QueryJdbc.MAX_QUERY_SECONDS));
            } finally {
                verify.run();
            }
        }
        if (!known.containsKey(pair)) {
            throw QueryFailure.technical();
        }
        return known.get(pair);
    }

    /**
     * 保留现有逐字段的歧义判断，批内只比较同列的候选编码或名单自身，不生成业务行查询。
     */
    private List<TextPair> batch(Basis basis, Field field, String left, String right, Map<TextPair, Boolean> known) {
        var pairs = new LinkedHashSet<TextPair>();
        pairs.add(new TextPair(left, right));
        if (!members.contains(left)) {
            return List.copyOf(pairs);
        }
        var targets = new LinkedHashSet<String>();
        if (members.contains(right)) {
            // 成员互比按无序对去重。
            targets.addAll(members);
        } else {
            // 先包含当前待核对值，再复用本列的正式编码。
            targets.add(right);
            var column = QueryCorpus.confirmedColumn(basis, field);
            var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
            if (fact != null) {
                for (var mapping : fact.getContent().path("valueMappings")) {
                    var code = mapping.path("code").asText();
                    if (!code.isBlank()) {
                        targets.add(code);
                    }
                }
            }
        }
        for (var target : targets) {
            for (var value : members) {
                // 超出单条上限的组合留到实际需要时再比较。
                var pair = new TextPair(value, target);
                if (!value.equals(target) && !known.containsKey(pair)) {
                    pairs.add(pair);
                }
                if (pairs.size() == SourceJdbc.MAX_TEXT_PAIRS) {
                    return List.copyOf(pairs);
                }
            }
        }
        return List.copyOf(pairs);
    }
}
