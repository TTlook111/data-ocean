package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.CandidateEvidence;
import com.dataocean.module.query.service.QueryProtocol.ColumnIdentity;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.JoinAssessment;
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
        if (comparison == null || "COUNT_SHARE".equals(plan.operation())) {
            // 旧回执和带分子参数的占比核对全部绑定值，不能只比较 WHERE 条件。
            return compiled.parameters().equals(second.compiled().parameters()) && leftFilters.equals(rightFilters);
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
     * 使用同一取证形状提供已选和未选的实际物理身份与绑定证据。
     */
    static CandidateEvidence candidateEvidence(Basis basis, Plan plan, Compiled compiled) {
        return candidateEvidence(basis, plan, compiled, null);
    }

    /**
     * 编译失败时提供实际检查的关系和日期，成功时记录实际 SQL 范围。
     */
    static CandidateEvidence candidateEvidence(Basis basis, Plan plan, Compiled compiled, JoinAssessment assessment) {
        var columns = basis.labels().keySet().stream()
                .map(field -> physical(basis, field))
                .filter(Objects::nonNull)
                .map(field -> new ColumnIdentity(
                        field.field(),
                        Ids.text(field.object()),
                        field.generation(),
                        Ids.text(field.column()),
                        Ids.text(field.revision())))
                .toList();
        var objects = compiled == null
                ? List.<String>of()
                : compiled.usage().objects().stream()
                        .map(QueryUsage.ObjectRef::objectId)
                        .toList();
        var dates = compiled == null
                ? List.<String>of()
                : compiled.parameters().stream()
                        .filter(LocalDate.class::isInstance)
                        .map(Object::toString)
                        .distinct()
                        .toList();
        var fieldOrder = Comparator.comparing(Field::table).thenComparing(Field::column);
        var keys = compiled == null
                ? List.<List<Field>>of()
                : compiled.joinKeys().stream()
                        .map(pair -> pair.stream().sorted(fieldOrder).toList())
                        .sorted(Comparator.comparing((List<Field> pair) -> pair.get(0), fieldOrder)
                                .thenComparing(pair -> pair.get(pair.size() - 1), fieldOrder))
                        .toList();
        return new CandidateEvidence(basis.snippet(), columns, plan, objects, dates, keys, assessment);
    }

    /** 物理列的身份来自实际发布快照。 */
    private record PhysicalField(Field field, long object, long generation, long column, long revision) {}

    /** 只记录实际可核验的目录列。 */
    private static PhysicalField physical(Basis basis, Field field) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        if (column == null) {
            return null;
        }
        var entry = basis.tables().get(field.table()).entry();
        return new PhysicalField(field, entry.id(), entry.generation(), column.columnId(), column.revisionId());
    }
}
