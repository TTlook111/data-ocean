package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QuerySql.Compiled;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 使用实际 SQL 血缘约束选片，重排名次不能决定同名表指向。
 */
final class QueryTableSelection {

    /**
     * 选片规则不持有请求或目录状态。
     */
    private QueryTableSelection() {
        // 选片通过静态入口完成。
    }

    /**
     * 用两个独立标识比对用户指定的对象和目录中的对象。
     */
    record Name(String schema, String table) {}

    /**
     * 规划只能读取限定后的候选，派发前再次核对实际使用对象。
     */
    record Scope(List<Basis> bases, Set<String> requiredObjects) {
        /**
         * 只在重排与指定表定位都结束后限制模型输入。明确指定的对象不允许静默截掉冲突依据。
         */
        Scope {
            if (bases.size() > QueryCorpus.MAX_PLAN_EVIDENCE) {
                if (!requiredObjects.isEmpty()) {
                    // 与从固定发布中定向补查的上限一致。
                    throw QueryFailure.resource();
                }
                bases = List.copyOf(bases.subList(0, QueryCorpus.MAX_PLAN_EVIDENCE));
            }
        }
    }

    /**
     * 复用已确认目录中的库或模式名。
     */
    static Name name(ObjectRef object) {
        return new Name(
                object.schema() == null || object.schema().isBlank() ? object.catalog() : object.schema(),
                object.name());
    }

    /**
     * 补查已经确认限定名时，直接用固定目标校验实际回读的候选。
     */
    static Optional<Scope> matchingScope(List<Basis> bases, Set<Name> targets) {
        var matched = bases.stream()
                .filter(basis -> basis.tables().values().stream()
                        .filter(table -> !table.columns().isEmpty())
                        .map(table ->
                                name(table.entry().observation().structure().object()))
                        .collect(Collectors.toSet())
                        .containsAll(targets))
                .toList();
        if (matched.isEmpty()) {
            // 单片段必须能支撑全部对象，不能拼接不同口径的证据。
            return Optional.empty();
        }
        var ids = matched.stream()
                .flatMap(basis -> basis.tables().values().stream())
                .filter(table -> targets.contains(
                        name(table.entry().observation().structure().object())))
                .map(table -> Ids.text(table.entry().id()))
                .collect(Collectors.toUnmodifiableSet());
        return Optional.of(new Scope(matched, ids));
    }

    /**
     * 物理表集合不唯一时请用户定位表。同表使用不同实际连接键时，当前发布无法确认关联口径。
     */
    static OptionalInt select(List<Compiled> compiled, Set<String> requiredObjects) {
        var objects = compiled.stream()
                .map(candidate -> candidate.usage().objects().stream()
                        .map(QueryUsage.ObjectRef::objectId)
                        .collect(Collectors.toUnmodifiableSet()))
                .toList();
        int first = -1;
        boolean conflictingKeys = false;
        for (int i = 0; i < objects.size(); i++) {
            // 同时核对用户明确指定的对象和候选实际使用的物理表。
            if (!objects.get(i).containsAll(requiredObjects)) {
                // 跳过缺少任一明确指代对象的候选。
                continue;
            }
            if (first == -1) {
                // 保留这一物理表组排名最靠前的完整片段。
                first = i;
            } else if (!objects.get(first).equals(objects.get(i))) {
                // 都能编译但会读取不同物理对象时，排序不能进行消歧。
                return OptionalInt.empty();
            } else if (!compiled.get(first).joinKeys().equals(compiled.get(i).joinKeys())) {
                // 比较实际等值键对，忽略 SQL 别名、联接顺序与等式方向。
                conflictingKeys = true;
            }
        }
        if (first == -1) {
            // 计划输入已限定对象，编译后仍越出该范围属于规划失败。
            throw QueryFailure.planTargetMismatch();
        }
        if (conflictingKeys) {
            // 同一物理表也可能存在当前归属与历史归属等不同口径。
            throw QueryFailure.knowledge();
        }
        return OptionalInt.of(first);
    }
}
