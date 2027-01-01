package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.CandidateEvidence;
import com.dataocean.module.query.service.QueryProtocol.ColumnIdentity;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.SelectionReview;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;
import com.dataocean.module.query.service.QuerySql.BoundFilter;
import com.dataocean.module.query.service.QuerySql.Compiled;
import com.dataocean.module.query.service.QuerySql.ValueComparison;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 已编译候选的实际物理投影、连接键及参数一致性。
 *
 * @param plan 实际采用的逻辑计划
 * @param basis 候选所用的已确认事实片段
 * @param compiled 编译后的 SQL 及其投影和血缘
 * @param parameterUse 实际参数引用的已确认取值证据
 * @param selection 提供给独立模型复核的候选选择依据
 */
record QueryCandidate(
        Plan plan, Basis basis, Compiled compiled, QueryUsage.ParameterUse parameterUse, SelectionReview selection) {

    /**
     * 比较实际筛选、日期、连接和结果口径，排序不能掩盖物理执行差异。
     */
    boolean sameOutcome(QueryCandidate second, ValueComparison comparison) {
        var left = compiled;
        var right = second.compiled();
        if (!Objects.equals(plan.operation(), second.plan().operation())
                || !left.columns().equals(right.columns())
                || !left.projection().equals(right.projection())
                || !Objects.equals(plan.grouping(), second.plan().grouping())
                || !Objects.equals(left.unit(), right.unit())
                || left.verifiesUnit() != right.verifiesUnit()) {
            // 投影或计量口径不同，立即保留差异。
            return false;
        }
        return sameFilters(second, comparison)
                && left.usage().sameObjects(right.usage())
                && left.joinKeys().equals(right.joinKeys());
    }

    /**
     * 使用实际编译值比较双方筛选和查询日期，兼容旧回执的等值规则。
     */
    private boolean sameFilters(QueryCandidate second, ValueComparison comparison) {
        var leftFilters = QuerySql.boundFilters(basis, plan);
        var rightFilters = QuerySql.boundFilters(second.basis(), second.plan());
        if (plan.operands() != null
                || "COUNT_SHARE".equals(plan.operation())
                || "EXPRESSION".equals(plan.operation())) {
            // 聚合内部也可绑定参数，必须同时核对实际模板及全部参数。
            return compiled.sql().equals(second.compiled().sql())
                    && compiled.parameters().equals(second.compiled().parameters())
                    && leftFilters.equals(rightFilters);
        }
        return Objects.equals(
                        comparisonTime(plan.time()),
                        comparisonTime(second.plan().time()))
                && containsFilters(basis, leftFilters, rightFilters, comparison)
                && containsFilters(second.basis(), rightFilters, leftFilters, comparison);
    }

    /**
     * 比较日期实际范围，展示用默认标记不改变筛选含义。
     */
    private TimeSelection comparisonTime(TimeSelection time) {
        return time == null ? null : new TimeSelection(time.field(), time.mode(), time.start(), time.end(), null);
    }

    /**
     * 同列同方向筛选按真实源列规则比较类型化值。
     */
    private boolean containsFilters(
            Basis basis, Set<BoundFilter> required, Set<BoundFilter> available, ValueComparison comparison) {
        return required.stream().allMatch(first -> available.stream()
                .anyMatch(second -> QuerySql.sameBoundFilter(basis, first, second, comparison)));
    }

    /**
     * 为已编译候选保留真实物理列、日期参数和连接键。
     */
    static CandidateEvidence candidateEvidence(Basis basis, Plan plan, Compiled compiled) {
        return candidateEvidence(basis, plan, compiled, true);
    }

    /** 由受理时的版本决定能否附加新字段，避免旧任务回放指纹变化。 */
    static CandidateEvidence candidateEvidence(Basis basis, Plan plan, Compiled compiled, boolean includeActual) {
        var columns = basis.labels().keySet().stream()
                .map(field -> physical(basis, field))
                .filter(Objects::nonNull)
                .toList();
        var objects = compiled.usage().objects().stream()
                .map(QueryUsage.ObjectRef::objectId)
                .toList();
        var dates = compiled.parameters().stream()
                .filter(LocalDate.class::isInstance)
                .map(Object::toString)
                .distinct()
                .toList();
        var fieldOrder = Comparator.comparing(Field::table).thenComparing(Field::column);
        var keys = compiled.joinKeys().stream()
                .map(pair -> pair.stream().sorted(fieldOrder).toList())
                .sorted(Comparator.comparing((List<Field> pair) -> pair.get(0), fieldOrder)
                        .thenComparing(pair -> pair.get(pair.size() - 1), fieldOrder))
                .toList();
        return new CandidateEvidence(
                basis.snippet(), columns, plan, objects, dates, keys, null, includeActual ? compiled.actual() : null);
    }

    /**
     * 只记录实际可核验的目录列，直接构建复核协议所需的列身份。
     */
    private static ColumnIdentity physical(Basis basis, Field field) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        if (column == null) {
            return null;
        }
        var entry = basis.tables().get(field.table()).entry();
        return new ColumnIdentity(
                field,
                Ids.text(entry.id()),
                entry.generation(),
                Ids.text(column.columnId()),
                Ids.text(column.revisionId()));
    }
}
