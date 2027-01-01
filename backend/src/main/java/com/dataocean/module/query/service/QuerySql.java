package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.MetricFormula;
import com.dataocean.module.governance.service.MetricRules;
import com.dataocean.module.governance.service.SemanticCatalog;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QuerySeriesWindowVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryJoinPath.Relation;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 把经治理的有限关系和运算编译为参数化只读 SQL，任何模型文本都不成为 SQL。
 */
final class QuerySql {

    /**
     * 没有审核客户端时不允许采用含正文的关联。
     */
    private final DefinitionReview review;

    /**
     * 无正文的目录检查无需访问内部服务。
     */
    QuerySql() {
        this(null);
    }

    /**
     * 执行编译使用当前受认证的客户端。
     */
    QuerySql(DefinitionReview review) {
        this.review = review;
    }

    /**
     * 输出列、实际血缘和参数固定后才允许派发。
     *
     * @param joinKeys 实际等值连接键对，忽略键对顺序和等式方向
     */
    record Compiled(
            String sql,
            List<Object> parameters,
            List<QueryColumnVO> columns,
            List<Field> projection,
            String unit,
            String scope,
            boolean verifiesUnit,
            QuerySeriesWindowVO series,
            QueryUsage usage,
            Set<Set<Field>> joinKeys,
            QueryProtocol.CompiledShape actual) {
        /** 复合查询和既有构造没有单分支回执。 */
        Compiled(
                String sql,
                List<Object> parameters,
                List<QueryColumnVO> columns,
                List<Field> projection,
                String unit,
                String scope,
                boolean verifiesUnit,
                QuerySeriesWindowVO series,
                QueryUsage usage,
                Set<Set<Field>> joinKeys) {
            this(sql, parameters, columns, projection, unit, scope, verifiesUnit, series, usage, joinKeys, null);
        }
    }

    /**
     * 实际筛选列及其 JDBC 类型化值，用于核对固定条件和跨发布等价性。
     */
    record BoundFilter(Field field, Object value, boolean excluded) {}

    /**
     * 按实际源列语义核对请求范围，字符串比较由源库提供。
     */
    @FunctionalInterface
    interface ValueComparison {
        /**
         * 在同一查询依据下，按目标列的源库比较规则判断两个筛选值是否等价。
         */
        boolean same(Basis basis, Field field, Object first, Object second);
    }

    /**
     * 用户绑定、合并及候选比较共同核对实际列、方向和数据库等值。
     */
    static boolean sameBoundFilter(Basis basis, BoundFilter first, BoundFilter second, ValueComparison comparison) {
        return first.field().equals(second.field())
                && first.excluded() == second.excluded()
                && comparison.same(basis, first.field(), first.value(), second.value());
    }

    /**
     * 治理允许的运算与封闭编译模板一一对应。
     */
    static final Map<String, String> FIELD_OPERATIONS = Map.of(
            "FIELD_SUM",
            "SUM",
            "FIELD_AVG",
            "AVG",
            "FIELD_MIN",
            "MIN",
            "FIELD_MAX",
            "MAX",
            "FIELD_COUNT",
            "COUNT",
            "FIELD_COUNT_DISTINCT",
            "COUNT_DISTINCT");

    /**
     * 标准聚合字段数，其他运算一律不接受。
     */
    private static final Map<String, Integer> ARITY = Map.of(
            "COUNT_DISTINCT",
            1,
            "SUM",
            1,
            "SUM_DIFFERENCE",
            2,
            "SUM_PRODUCT",
            2,
            "SUM_PER_DISTINCT",
            2,
            "SUM_RATIO",
            2,
            "COUNT_SHARE",
            2,
            "EXPRESSION",
            0);

    /**
     * 指标修订把可执行规则存为固定 JSON，编译时按明确类型读取。
     */
    private static final JsonMapper RULES_JSON = JsonMapper.builder().build();

    /**
     * 从指标引用的确切目录列解析公式顺序，兼顾带模式的表列名。
     */
    static List<Field> confirmedMetricFields(Basis basis, GovernanceFactVO metric, MetricFormula formula) {
        if (metric.getDependencies() == null) {
            // 缺少依赖快照时不能从全目录补选同名列。
            return List.of();
        }
        var fields = new ArrayList<Field>();
        for (var reference : formula.fields()) {
            // 只在公式实际确认的依赖中查列，不能以同名或片段外的字段替代。
            var matches = metric.getDependencies().stream()
                    .filter(dependency -> "COLUMN".equals(dependency.getKind()))
                    .map(dependency -> basis.fields().get(dependency.getTargetId()))
                    .filter(field -> field != null && basis.labels().containsKey(field))
                    .filter(field -> matchesFieldReference(basis, field, reference))
                    .distinct()
                    .toList();
            if (matches.size() != 1) {
                // 缺少列或同时命中多个物理列时，当前片段不能证明公式输入。
                return List.of();
            }
            fields.add(matches.get(0));
        }
        return List.copyOf(fields);
    }

    /**
     * 将确认后的固定条件合并进实际计划。已提及同列时校验类型化值，拒绝替换指标范围。
     */
    Plan applyMetricFilters(Basis basis, Plan plan) {
        if (plan.operation() == null || !ARITY.containsKey(plan.operation()) || plan.filters() == null) {
            // 明细及无效计划仍走原有检查。
            return plan;
        }
        var rules = metricRules(basis, metric(basis, plan), plan.metric());
        var fixed = fixedFilters(basis, rules);
        var filters = new ArrayList<>(plan.filters());
        for (var required : fixed) {
            // 编译和复核统一使用已确认的源字段原值。
            var field = required.field();
            var bound = bindFilter(basis, required);
            for (var filter : filters) {
                if (filter == null || filter.field() == null || filter.value() == null) {
                    throw QueryFailure.knowledge();
                }
                if (field.equals(filter.field())
                        && bound.value().equals(bindFilter(basis, filter).value()) == filter.excluded()) {
                    // 用户或模型给出的相反条件不能将已确认指标改成另一个口径。
                    throw QueryFailure.knowledge();
                }
            }
            filters.removeIf(filter -> field.equals(filter.field()) && !filter.excluded());
            filters.add(required);
        }
        if (rules.getRequiredFilterFieldIds() != null) {
            for (var requiredId : rules.getRequiredFilterFieldIds()) {
                // 指标口径要求单一范围时，一个不等值或多个值均不能代替。
                var field = basis.fields().get(requiredId);
                long matches = filters.stream()
                        .filter(filter -> filter != null && Objects.equals(field, filter.field()) && !filter.excluded())
                        .count();
                if (field == null || matches != 1) {
                    throw QueryFailure.knowledge();
                }
            }
        }
        return withTime(plan, filters, plan.time());
    }

    /**
     * 分组与去重键来自不同表时，需要额外证明被计入的记录集合。
     */
    static boolean crossTableCount(Plan plan) {
        return "COUNT_DISTINCT".equals(plan.operation())
                && plan.grouping() != null
                && !plan.fields().isEmpty()
                && !plan.fields().get(0).table().equals(plan.grouping().field().table());
    }

    /**
     * 溯源只标明可以从确认修订证明的固定值，实际编译仍须核对完整绑定。
     */
    List<Condition> provenFixedFilters(Basis basis, Plan plan) {
        if (plan.operation() == null || !ARITY.containsKey(plan.operation())) {
            // 明细等其他运算没有聚合指标的固定条件。
            return List.of();
        }
        try {
            return fixedFilters(basis, metricRules(basis, metric(basis, plan), plan.metric()));
        } catch (QueryFailure incomplete) {
            // 仅作为固定值来源的查验，缺证由各候选的编译规则处理。
            return List.of();
        }
    }

    /**
     * 将验证过的治理依赖解析为实际筛选列和值。
     */
    private List<Condition> fixedFilters(Basis basis, MetricRulesDTO rules) {
        return rules.getFixedFilters().stream()
                .map(filter -> new Condition(basis.fields().get(filter.getFieldId()), filter.getValue()))
                .toList();
    }

    /**
     * 比较实际生效的列和值，日期维度的绑定由时间条件提供。
     */
    static Set<BoundFilter> boundFilters(Basis basis, Plan plan) {
        return plan.filters().stream()
                .filter(filter -> plan.time() == null || !plan.time().field().equals(filter.field()))
                .map(filter -> bindFilter(basis, filter))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 固定条件匹配和跨发布比较使用编译时相同的目录列与参数类型。
     */
    static BoundFilter bindFilter(Basis basis, Condition filter) {
        var column = QueryCorpus.confirmedColumn(basis, filter.field());
        if (column == null) {
            // 不给还未获得确认的列推断可比较的参数类型。
            throw QueryFailure.knowledge();
        }
        return new BoundFilter(filter.field(), parameter(column.nativeType(), filter.value()), filter.excluded());
    }

    /**
     * 指标执行规则必须完整，且每个字段均属于已确认指标依赖和当前片段。
     */
    private MetricRulesDTO metricRules(Basis basis, GovernanceFactVO fact, String plannedMetric) {
        boolean identified = fact.getLabel().equals(plannedMetric);
        var content = fact.getContent().path("metricRules");
        if (content.isMissingNode() || content.isNull()) {
            // 只有已匹配实际公式的确认指标可定位到这次规则缺失。
            throw identified
                    ? QueryFailure.knowledge(new QueryFailure.Gap("METRIC_RULES", fact.getRevisionId(), List.of()))
                    : QueryFailure.knowledge();
        }
        var missing = !identified || fact.getDependencies() == null
                ? List.<String>of()
                : fact.getDependencies().stream()
                        .filter(dependency -> "COLUMN".equals(dependency.getKind()))
                        .map(dependency -> dependency.getTargetId())
                        .filter(id -> !basis.fields().containsKey(id))
                        .distinct()
                        .sorted()
                        .toList();
        if (!missing.isEmpty()) {
            // 确认的指标给出完整所需字段，同一指标的不同缺失集合分别办理。
            throw QueryFailure.knowledge(new QueryFailure.Gap("METRIC_COLUMNS", fact.getRevisionId(), missing));
        }
        var rules = confirmedMetricRules(basis, fact);
        if (rules == null) {
            // 旧发布或失效依赖无法作为当前执行依据。
            throw QueryFailure.knowledge();
        }
        return rules;
    }

    /**
     * 规划证据和 SQL 使用同一份可验证的确认规则。旧发布不输出推测的规则。
     */
    static MetricRulesDTO confirmedMetricRules(Basis basis, GovernanceFactVO fact) {
        var content = fact.getContent().path("metricRules");
        if (!content.isObject() || fact.getDependencies() == null) {
            // 旧发布缺少明确规则时不能用文字猜测默认日期或固定条件。
            return null;
        }
        try {
            var rules = RULES_JSON.treeToValue(content, MetricRulesDTO.class);
            var fields = fact.getDependencies().stream()
                    .filter(dependency -> "COLUMN".equals(dependency.getKind()))
                    .map(dependency -> dependency.getTargetId())
                    .collect(Collectors.toSet());
            Function<String, String> type = id -> {
                // 即使目录存在该字段，指标未确认引用时也不得作为执行口径。
                var column = fields.contains(id)
                        ? QueryCorpus.confirmedColumn(basis, basis.fields().get(id))
                        : null;
                return column == null ? null : column.nativeType();
            };
            if (!MetricRules.complete(rules, type)) {
                return null;
            }
            var formula = MetricFormula.parse(fact.getContent().path("rule").asString());
            if (formula != null && formula.composite()) {
                // 发布验算和正式查询均从同版公式解析操作数，不信任模型声明的字段类型。
                var inputs = confirmedMetricFields(basis, fact, formula);
                var ids = inputs.stream()
                        .map(field -> QueryCorpus.confirmedColumn(basis, field))
                        .filter(Objects::nonNull)
                        .map(column -> Ids.text(column.columnId()))
                        .toList();
                if (!MetricRules.validOperands(formula, rules, ids, type)) {
                    return null;
                }
            }
            return rules;
        } catch (JacksonException invalid) {
            // 旧格式或非法治理正文不应成为模型参数修复任务。
            return null;
        }
    }

    /**
     * 只改变业务日期条件，保留同一结构化计划中已确定的指标、字段和其他业务参数。
     */
    Plan withTime(Plan plan, List<QueryProtocol.Condition> filters, TimeSelection time) {
        return new Plan(
                plan.decision(),
                plan.clarification(),
                plan.binding(),
                plan.operation(),
                plan.metric(),
                plan.unit(),
                plan.fields(),
                filters,
                time,
                plan.grouping(),
                plan.section(),
                plan.factor());
    }

    /**
     * 日期解析失败不能变成数据库的隐式日期转换。
     */
    private LocalDate parseDay(String text) {
        try {
            return LocalDate.parse(text);
        } catch (DateTimeException invalid) {
            throw QueryFailure.invalidParameter();
        }
    }

    /**
     * 编译有限读操作，并按已确认指标及所有实际依赖检查口径。
     */
    Compiled compile(Basis basis, Plan proposal, boolean mysql, String database) {
        if ("STATE_END".equals(proposal.operation()) || "STATE_AVG".equals(proposal.operation())) {
            // 业务时间类型已经在受权语义计划中明确指定。
            return temporalInput(basis, proposal, mysql, database);
        }
        if (proposal.program() != null) {
            // 多个分支先分别聚合，在同一个只读语句中形成受限计算输入。
            return analysisInput(basis, proposal, mysql, database);
        }
        if (proposal.operands() != null) {
            // 两个标量必须在同一执行快照内分别聚合。
            return aggregateBranches(basis, proposal, mysql, database);
        }
        return compileLeaf(basis, proposal, mysql, database, false);
    }

    /**
     * 自然月必须在源端完成分组，不能从每天的去重结果相加。
     */
    private Compiled compileLeaf(Basis basis, Plan proposal, boolean mysql, String database, boolean monthly) {
        var plan = applyMetricFilters(basis, proposal);
        if (plan.operation() == null
                || plan.fields() == null
                || plan.filters() == null
                || plan.fields().isEmpty()
                || plan.fields().size() > 4
                || plan.filters().size() > 8) {
            throw QueryFailure.knowledge();
        }
        if (plan.factor() != null
                && (!"COUNT_SHARE".equals(plan.operation())
                        || !Set.of(10, 100).contains(plan.factor())
                        || plan.unit() == null
                        || !MetricRules.validUnit(plan.unit()))) {
            throw QueryFailure.invalidParameter();
        }
        // 临时操作不借用正式指标标识，使用独立的单列编译路径。
        boolean temporary = FIELD_OPERATIONS.containsKey(plan.operation());
        Integer arity = temporary ? Integer.valueOf(1) : ARITY.get(plan.operation());
        if (arity == null && !"VALUES".equals(plan.operation())
                || arity != null && arity != 0 && arity != plan.fields().size()) {
            throw QueryFailure.knowledge();
        }
        var required = new LinkedHashSet<String>();
        var usage = new QueryUsage.Capture(basis);
        for (var field : plan.fields()) {
            // 接受的投影与库表标识全部来自真实目录。
            checkField(basis, field);
            required.add(field.table());
            usage.field(field, arity == null ? "SELECT" : "COMPUTE");
        }
        for (var filter : plan.filters()) {
            // 列必须在同版证据中，值不参与 SQL 拼接。
            if (filter == null
                    || filter.value() == null
                    || filter.value().isBlank()
                    || filter.value().length() > 120) {
                throw QueryFailure.knowledge();
            }
            checkField(basis, filter.field());
        }
        var time = plan.time();
        var comparison = QueryMonthComparison.from(time);
        if (time != null && !QueryCorpus.isDateField(basis, time.field())) {
            throw QueryFailure.knowledge();
        }
        if (comparison != null
                && (arity == null
                        || plan.filters().stream()
                                .anyMatch(filter -> time.field().equals(filter.field())))) {
            // 必须在合并重复日期条件之前拒绝比较窗口外的额外限制。
            throw QueryFailure.knowledge();
        }
        // AND 条件顺序不改变业务含义，固定顺序也使等价执行指纹一致。
        var filters = plan.filters().stream()
                .filter(item -> time == null || !time.field().equals(item.field()))
                .sorted(Comparator.comparing(
                                (QueryProtocol.Condition item) -> item.field().table())
                        .thenComparing(item -> item.field().column())
                        .thenComparing(QueryProtocol.Condition::value)
                        .thenComparing(QueryProtocol.Condition::excluded))
                .toList();
        filters.forEach(filter -> required.add(filter.field().table()));
        var columns = new ArrayList<QueryColumnVO>();
        var projection = new ArrayList<>(plan.fields());
        var unit = "";
        var meaning = "";
        Field unitField = null;
        SemanticCatalog.Expression tree = null;
        var expressionParameters = new ArrayList<Object>();
        if (temporary) {
            // 限定单一获准对象和固定单位，不接受公式字符串、隐式连接或倍率。
            var field = plan.fields().get(0);
            var column = QueryCorpus.confirmedColumn(basis, field);
            var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
            if (fact == null
                    || plan.unit() == null
                    || !MetricRules.validUnit(plan.unit())
                    || !plan.unit().equals(fact.getContent().path("unit").asString(""))
                    || !FIELD_OPERATIONS
                            .get(plan.operation())
                            .equals(fact.getContent().path("usageRule").asString(""))
                    || !Set.of("FIELD_COUNT", "FIELD_COUNT_DISTINCT").contains(plan.operation())
                            && !column.nativeType()
                                    .toLowerCase(Locale.ROOT)
                                    .matches(
                                            "(tinyint|smallint|mediumint|int|integer|bigint|decimal|numeric|double|float|real).*")
                    || time == null
                    || comparison != null
                    || !field.table().equals(time.field().table())
                    || filters.stream()
                            .anyMatch(item -> !field.table().equals(item.field().table()))
                    || plan.grouping() != null
                            && !field.table().equals(plan.grouping().field().table())) {
                throw QueryFailure.knowledge();
            }
            usage.fact(fact);
            unit = plan.unit();
            meaning = "临时计算，按本次指定范围汇总已授权字段。";
            columns.add(new QueryColumnVO(
                    "value",
                    "临时计算 · " + detailColumn(basis, field).getLabel() + " · "
                            + FIELD_OPERATIONS.get(plan.operation())));
        } else if (arity != null) {
            // 核验真实表达式与确认指标，不让模型擅改字段、单位或必需连接。
            var metric = metric(basis, plan);
            usage.fact(metric);
            if ("EXPRESSION".equals(plan.operation())) {
                // 只读取实际发布快照中的树，列序已由确切公式与依赖匹配。
                var formula =
                        MetricFormula.parse(metric.getContent().path("rule").asString());
                tree = formula.bound(IntStream.range(0, plan.fields().size())
                        .mapToObj(Integer::toString)
                        .toList());
            }
            for (var fact : metric.getDependencies()) {
                // 指标可引用多种可选维度。全部引用都要核实，只有执行表达式使用的表才参与连接。
                if ("COLUMN".equals(fact.getKind())) {
                    checkField(basis, basis.fields().get(fact.getTargetId()));
                }
            }
            var rules = metricRules(basis, metric, plan.metric());
            if (plan.grouping() != null
                    && rules.getDimensionFieldIds() != null
                    && rules.getDimensionFieldIds().stream()
                            .noneMatch(id -> plan.grouping().field() != null
                                    && plan.grouping()
                                            .field()
                                            .equals(basis.fields().get(id)))) {
                // 分组清单只能收窄原有可用范围。即使命中，仍核对真实列、关联基数和输出权限。
                throw QueryFailure.knowledge();
            }
            if ("COUNT_SHARE".equals(plan.operation())) {
                // 分子条件必须留在条件计数中，不能由模型通过外层筛选或分组缩小分母。
                var field = plan.fields().get(1);
                if (filters.stream().anyMatch(filter -> field.equals(filter.field()))
                        || plan.grouping() != null
                                && field.equals(plan.grouping().field())) {
                    throw QueryFailure.knowledge();
                }
                var formula =
                        MetricFormula.parse(metric.getContent().path("rule").asString());
                expressionParameters.add(bindFilter(basis, new Condition(field, formula.subsetValue()))
                        .value());
                usage.field(field, "FILTER");
                // 只有整轮通过分子核验后才会将这份执行血缘写入许可。
                usage.field(field, "SHARE_SUBSET");
            }
            if ("BUSINESS_DAY".equals(rules.getDateMode())) {
                // 即使调用者绕过日期解析，编译也不能生成缺少确认业务日的 SQL。
                var date = basis.fields().get(rules.getDateFieldId());
                if (plan.time() == null
                        ? filters.stream().noneMatch(filter -> date.equals(filter.field()))
                        : !date.equals(plan.time().field())) {
                    throw QueryFailure.knowledge();
                }
            }
            if ("COLUMN".equals(rules.getUnitMode())) {
                // 同行币种值必须一致，实际 SQL 负责提供单位核验列。
                unitField = basis.fields().get(rules.getUnitFieldId());
                required.add(unitField.table());
                projection.add(unitField);
                usage.field(unitField, "UNIT_CHECK");
            } else if ("FIXED".equals(rules.getUnitMode())) {
                // 模型可以省略单位，但不能把不同分母的提议改贴成已确认单位。
                unit = plan.factor() != null ? plan.unit() : rules.getUnit();
                if (plan.unit() != null
                        && !plan.unit().isBlank()
                        && !plan.unit().equals(unit)) {
                    throw QueryFailure.knowledge();
                }
            }
            // 实际分组或额外筛选可能改变指标默认描述的统计范围，不能把默认范围拼进本轮说明。
            var fixed = fixedFilters(basis, rules);
            boolean narrowed = filters.stream()
                    .anyMatch(filter -> !QueryCorpus.isDateField(basis, filter.field()) && !fixed.contains(filter));
            if (narrowed || plan.grouping() != null) {
                // 不回显可能受限的筛选值，分组与截取数量从实际编译结果补入。
                meaning = metric.getLabel() + (narrowed ? "已按指定条件筛选。" : "按各组分别统计。");
            } else {
                // 原样展示已确认的两段文字，仅合并完全相同的展示文本。
                var content = metric.getContent();
                meaning = Stream.of(
                                content.path("meaning").asString(),
                                content.path("usage").asString())
                        .distinct()
                        .collect(Collectors.joining());
            }
            columns.add(new QueryColumnVO("value", metric.getLabel()));
        } else {
            // 明细保留实际列标识，展示名取同版确认的字段治理。
            plan.fields().forEach(field -> columns.add(detailColumn(basis, field)));
        }

        // 顺序由已核验的时间模式指定，不能拿聚合值的排序替代日历顺序。
        boolean descendingDays = time != null && "TREND_DESC".equals(time.mode());
        boolean trend = descendingDays || time != null && "TREND".equals(time.mode());
        var grouping = plan.grouping();
        if (grouping != null) {
            // 使用同一发布的已确认列，并继续执行正常的关联基数与输出权限检查。
            if (arity == null
                    || trend
                            && (grouping.limit() != null
                                    || grouping.order() != null
                                    || grouping.field().equals(time.field()))
                    || comparison != null
                    || grouping.order() != null && !Set.of("ASC", "DESC").contains(grouping.order())
                    || grouping.limit() != null
                            && (grouping.order() == null
                                    || grouping.limit() < 1
                                    || grouping.limit() > QueryJdbc.MAX_RESULT_ROWS)) {
                throw QueryFailure.knowledge();
            }
            checkField(basis, grouping.field());
            var measuredUnitField = unitField;
            if (grouping.order() != null
                    && measuredUnitField != null
                    && filters.stream()
                            .noneMatch(filter -> measuredUnitField.equals(filter.field()) && !filter.excluded())) {
                // 排名涉及所有候选组，结果前几行的单位一致不足以证明组间可以比较。
                throw QueryFailure.knowledge();
            }
            required.add(grouping.field().table());
            projection.add(grouping.field());
            usage.field(grouping.field(), "SELECT");
            usage.field(grouping.field(), "GROUP");
            usage.field(grouping.field(), "ORDER");
        }
        if (time != null) {
            // 校验闭区间、类型、资源上限及比较窗口，不从原话推算任何日期。
            if (time.start() == null
                    || time.end() == null
                    || time.mode() == null
                    || !Set.of("DAY", "TREND", "TREND_DESC", "RANGE", "MONTH_COMPARE")
                            .contains(time.mode())) {
                throw QueryFailure.invalidParameter();
            }
            var start = parseDay(time.start());
            var end = parseDay(time.end());
            if (comparison == null
                    && (end.isBefore(start)
                            || ChronoUnit.DAYS.between(start, end) > 365
                            || "DAY".equals(time.mode()) && !start.equals(end))) {
                throw QueryFailure.resource();
            }
            required.add(time.field().table());
            projection.add(time.field());
            usage.field(time.field(), "FILTER");
            if (trend || comparison != null) {
                // 日期也是结果维度、分组键和排序键。
                usage.field(time.field(), "SELECT");
                usage.field(time.field(), "GROUP");
                usage.field(time.field(), "ORDER");
            }
        }
        var aliases = new LinkedHashMap<String, String>();
        required.forEach(name -> aliases.put(name, "t" + aliases.size()));
        var selected =
                plan.fields().stream().map(f -> sqlField(f, aliases, mysql)).toList();
        String dimension = grouping == null ? null : sqlField(grouping.field(), aliases, mysql);
        var renderer = new QueryExpression(basis, plan.fields(), selected, expressionParameters, usage);
        boolean distinct = tree != null && "DISTINCT_BY".equals(tree.operator());
        String select;
        if (distinct) {
            // 只允许唯一键和数值列来自同一物理行，维度保留在内层去重键中。
            if (trend || comparison != null || grouping != null && grouping.order() != null) {
                throw QueryFailure.knowledge();
            }
            select = renderer.distinctRows(tree);
            if (dimension != null) {
                dimension += " AS group_value";
            }
        } else if (tree != null) {
            select = renderer.compile(tree);
        } else {
            select = arity == null ? String.join(", ", selected) : aggregate(plan.operation(), selected, plan.factor());
        }
        String measure = select;
        String date = time == null ? null : sqlField(time.field(), aliases, mysql);
        var parameters = new ArrayList<Object>();
        String periodColumn =
                monthly ? (mysql ? "DATE_FORMAT(" + date + ", '%Y-%m')" : "TO_CHAR(" + date + ", 'YYYY-MM')") : date;
        if (trend) {
            if (grouping != null) {
                // 同一日期可以有多个业务组，返回独立的维度列。
                columns.add(
                        0,
                        new QueryColumnVO(
                                "dimension",
                                detailColumn(basis, grouping.field()).getLabel()));
                select = dimension + ", " + select;
            }
            columns.add(0, new QueryColumnVO("date", "业务日期"));
            select = periodColumn + ", " + select;
        } else if (comparison != null) {
            // 日期和值均用参数绑定，分组只使用此模板定义的第一列。
            columns.add(0, new QueryColumnVO(QueryMonthComparison.COLUMN, "业务月份"));
            select = "CASE WHEN " + date + " BETWEEN ? AND ? THEN CAST(? AS CHAR(7)) ELSE CAST(? AS CHAR(7)) END, "
                    + select;
            parameters.addAll(List.of(
                    comparison.base().atDay(1), comparison.base().atEndOfMonth(),
                    comparison.base().toString(), comparison.target().toString()));
        } else if (grouping != null) {
            // 表头与实际分组列对应，指标保持独立的业务名称和单位。
            columns.add(
                    0,
                    new QueryColumnVO(
                            "dimension", detailColumn(basis, grouping.field()).getLabel()));
            select = dimension + ", " + select;
        }
        // 重复引用的常量按投影与排序实际出现顺序分别绑定。
        parameters.addAll(expressionParameters);
        if (unitField != null) {
            // SUM、差额和及 COUNT DISTINCT 都忽略空操作数，单位校验使用相同的参与行。
            var identifier = sqlField(unitField, aliases, mysql);
            var contributing =
                    selected.stream().map(field -> field + " IS NOT NULL").collect(Collectors.joining(" AND "));
            var contribution = "CASE WHEN " + contributing + " THEN ";
            var unitValue = contribution + identifier + " END";
            // 字节顺序能区别大小写不同的计量单位，完整性单独核算空值。
            var exactUnit = mysql ? "CAST(" + unitValue + " AS BINARY)" : "(" + unitValue + ") COLLATE \"C\"";
            select += ", MIN(" + unitValue + "), MIN(" + exactUnit + ") = MAX(" + exactUnit + "), COUNT(" + unitValue
                    + ") = COUNT(" + contribution + "1 END)";
        }
        var sql = new StringBuilder(distinct ? "SELECT DISTINCT " : "SELECT ")
                .append(select)
                .append(" FROM ");
        // 每个去重对象的均值以分母为起点，缺少明细的对象仍计入同一业务范围。
        boolean perKey = "SUM_PER_DISTINCT".equals(plan.operation());
        var first = perKey ? plan.fields().get(1).table() : required.iterator().next();
        sql.append(sqlTable(basis, first, mysql, database)).append(' ').append(aliases.get(first));
        var path = new QueryJoinPath(review).select(basis, required, first, plan, filters, distinct);
        join(
                basis,
                path,
                aliases,
                mysql,
                database,
                sql,
                usage,
                perKey ? plan.fields().get(0).table() : null);
        var joinKeys = path.values().stream()
                .flatMap(relation -> relation.keys().stream())
                .map(pair -> Set.of(pair.left(), pair.right()))
                .collect(Collectors.toUnmodifiableSet());

        var predicates = new ArrayList<String>();
        var uses = new ArrayList<QueryProtocol.PredicateUse>();
        Field groupKey = null;
        Field axis = null;
        String direction = null;
        Integer maximum = null;
        var scope = new ArrayList<String>();
        if (comparison != null) {
            // 两个自然月各自限制参与行，非连续月份也不读取中间任意日期。
            predicates.add("(" + date + " BETWEEN ? AND ? OR " + date + " BETWEEN ? AND ?)");
            parameters.addAll(List.of(
                    comparison.base().atDay(1), comparison.base().atEndOfMonth(),
                    comparison.target().atDay(1), comparison.target().atEndOfMonth()));
            scope.add("基准月 " + comparison.base() + "、对比月 " + comparison.target() + "，按月分别汇总");
        } else if (time != null) {
            boolean windowed = trend || "RANGE".equals(time.mode());
            predicates.add(date + (windowed ? " BETWEEN ? AND ?" : " = ?"));
            parameters.add(parseDay(time.start()));
            if (windowed) {
                parameters.add(parseDay(time.end()));
            }
            var window = windowed ? time.start() + " 至 " + time.end() : time.start();
            scope.add(Boolean.TRUE.equals(time.defaulted()) ? (trend ? "默认最近 7 天 " : "默认当前业务日 ") + window : window);
        }
        // 同列已核实名单和分组取值共用集合绑定。排除条件、独立等值与不同列继续取交集。
        var members = filters.stream()
                .filter(filter -> !filter.excluded()
                        && (Boolean.TRUE.equals(filter.member())
                                || grouping != null && grouping.field().equals(filter.field())))
                .collect(Collectors.groupingBy(Condition::field));
        var boundSets = new LinkedHashSet<Field>();
        for (var filter : filters) {
            var field = filter.field();
            var values = members.getOrDefault(field, List.of());
            if (values.size() > 1 && values.contains(filter)) {
                // 保持排序后的参数位置，每一列只在第一个成员处生成一次 IN。
                if (!boundSets.add(field)) {
                    continue;
                }
                usage.field(field, "FILTER");
                var markers = String.join(", ", Collections.nCopies(values.size(), "?"));
                predicates.add(sqlField(field, aliases, mysql) + " IN (" + markers + ")");
                for (var member : values) {
                    // 与实际占位符一起生成来源，不能把排序后的下标当成原计划下标。
                    parameters.add(bindFilter(basis, member).value());
                    uses.add(new QueryProtocol.PredicateUse(
                            field, "IN", plan.filters().indexOf(member), parameters.size()));
                }
                continue;
            }
            // 采用真实列类型，避免依赖数据库隐式类型转换。
            usage.field(field, "FILTER");
            predicates.add(sqlField(field, aliases, mysql) + (filter.excluded() ? " <> ?" : " = ?"));
            var argument = bindFilter(basis, filter).value();
            parameters.add(argument);
            uses.add(new QueryProtocol.PredicateUse(
                    field, filter.excluded() ? "NE" : "EQ", plan.filters().indexOf(filter), parameters.size()));
            // 业务取值可能本身受限，只有执行逻辑使用形如 sku.code = ? 的实际值。
            if (argument instanceof LocalDate day) {
                scope.add(day.toString());
            }
        }
        if (!predicates.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", predicates));
        }
        if (distinct) {
            var outer = dimension == null ? "" : "group_value, ";
            sql.insert(0, "SELECT " + outer + "SUM(source_value) FROM (").append(") rows_by_key");
            dimension = "group_value";
        }
        if (trend) {
            // 两种方向使用完全相同的日期键与过滤参数。
            axis = time.field();
            sql.append(" GROUP BY ").append(periodColumn);
            if (grouping != null) {
                // 按实际日期和维度共同分组，不截断参与聚合的成员。
                groupKey = grouping.field();
                sql.append(", ").append(dimension);
            }
            sql.append(" ORDER BY ").append(periodColumn);
            if (descendingDays) {
                // SQL 方向只从封闭模式生成。
                sql.append(" DESC");
            }
            if (grouping != null) {
                // 日期内按同一维度稳定排列。
                sql.append(", ").append(dimension).append(" ASC");
            }
        } else if (comparison != null) {
            sql.append(" GROUP BY 1 ORDER BY 1");
        } else if (grouping != null) {
            // 固定空指标排后，以维度作为并列结果的稳定顺序。
            groupKey = grouping.field();
            sql.append(" GROUP BY ").append(dimension).append(" ORDER BY ");
            scope.add("按" + columns.get(0).getLabel() + "分组");
            if (grouping.order() != null) {
                // 排序取指标投影，维度值只用于消除并列顺序的不确定性。
                direction = grouping.order();
                parameters.addAll(expressionParameters);
                sql.append("CASE WHEN ")
                        .append(measure)
                        .append(" IS NULL THEN 1 ELSE 0 END, 2 ")
                        .append(grouping.order())
                        .append(", ");
            }
            sql.append("1 ASC");
            if (grouping.limit() != null) {
                // 只绑定有界整数，截取作用在已分组并排序的数据库结果上。
                sql.append(" LIMIT ?");
                maximum = grouping.limit();
                parameters.add(grouping.limit());
                scope.add("取前 " + grouping.limit() + " 组");
            }
        }
        var scopeText = scope.isEmpty() ? meaning : String.join("、", scope) + "。 " + meaning;
        return new Compiled(
                sql.toString(),
                parameters,
                columns,
                List.copyOf(projection),
                unit,
                scopeText,
                unitField != null,
                trend && grouping == null ? new QuerySeriesWindowVO(time.start(), time.end()) : null,
                usage.finish(aliases.keySet()),
                joinKeys,
                new QueryProtocol.CompiledShape(List.copyOf(uses), axis, groupKey, direction, maximum));
    }

    /**
     * 聚合必须匹配发布中已确认的指标公式。
     */
    GovernanceFactVO metric(Basis basis, Plan plan) {
        Integer arity = ARITY.get(plan.operation());
        if (arity == null
                || plan.fields() == null
                || arity != 0 && plan.fields().size() != arity) {
            throw QueryFailure.knowledge();
        }
        var metrics = basis.facts().values().stream()
                .filter(f -> "METRIC".equals(f.getTarget().getKind()))
                .toList();
        // 执行端只接受精确引用。没有名称的历史计划也必须能唯一定位物理表达式。
        var matches = metrics.stream()
                .filter(f -> plan.metric() == null
                        || plan.metric().isBlank()
                        || plan.metric().equals(f.getLabel()))
                .filter(f -> matchesFormula(basis, plan, f))
                .toList();
        if (matches.size() != 1) {
            // 指定了已确认的指标时，不用同片段里的其他指标替代它的计算口径。
            throw QueryFailure.knowledge();
        }
        return matches.get(0);
    }

    /**
     * 公式可写真实模式名，运算顺序和实际目录列须与计划一致。
     */
    private boolean matchesFormula(Basis basis, Plan plan, GovernanceFactVO fact) {
        var formula = MetricFormula.parse(fact.getContent().path("rule").asString());
        if (formula == null || !plan.operation().equals(formula.operation())) {
            // 只比较通过治理公式语法核对的同类运算。
            return false;
        }
        if (formula.composite()) {
            // 复合公式可能仅分子条件不同，不能只凭字段相同自动选择。
            return fact.getLabel().equals(plan.metric())
                    && plan.fields().equals(confirmedMetricFields(basis, fact, formula));
        }
        for (int i = 0; i < plan.fields().size(); i++) {
            // 以确切目录中的模式和物理列核对当前运算位置。
            if (!matchesFieldReference(
                    basis, plan.fields().get(i), formula.fields().get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 列必须属于同版候选表，带模式时只接受已采集的实际模式。
     */
    private static boolean matchesFieldReference(Basis basis, Field field, String reference) {
        var table = field == null ? null : basis.tables().get(field.table());
        if (table == null) {
            // 片段外的表不能为公式提供字段。
            return false;
        }
        var logical = field.table() + "." + field.column();
        if (reference.equalsIgnoreCase(logical)) {
            // 已有确切逻辑表名的引用不要求补写模式。
            return true;
        }
        var schema = table.entry().observation().structure().object().schema();
        return schema != null && reference.equalsIgnoreCase(schema + "." + logical);
    }

    /**
     * 按已核实的连接顺序生成 SQL，记录全部实际参与连接的对象与字段。
     */
    private void join(
            Basis basis,
            Map<String, Relation> path,
            Map<String, String> aliases,
            boolean mysql,
            String database,
            StringBuilder sql,
            QueryUsage.Capture usage,
            String optionalMeasure) {
        for (var step : path.entrySet()) {
            // 保持原计划表的别名，中间表只在 JOIN 时分配别名。
            var next = step.getKey();
            var relation = step.getValue();
            var alias = aliases.computeIfAbsent(next, name -> "t" + aliases.size());
            var conditions = relation.keys().stream()
                    .map(p -> sqlField(p.left(), aliases, mysql) + " = " + sqlField(p.right(), aliases, mysql))
                    .collect(Collectors.joining(" AND "));
            usage.fact(relation.fact());
            for (var key : relation.keys()) {
                // 每个实际写入 ON 的复合键字段都保留稳定编号。
                usage.field(key.left(), "JOIN");
                usage.field(key.right(), "JOIN");
            }
            sql.append(next.equals(optionalMeasure) ? " LEFT JOIN " : " JOIN ")
                    .append(sqlTable(basis, next, mysql, database))
                    .append(' ')
                    .append(alias)
                    .append(" ON ")
                    .append(conditions);
        }
    }

    /**
     * 严格检查模型字段是当前片段中的实际字段，表由 JDBC 真实目录提供。
     */
    private void checkField(Basis basis, Field field) {
        if (field == null
                || !basis.labels().containsKey(field)
                || !basis.tables().containsKey(field.table())) {
            throw QueryFailure.knowledge();
        }
    }

    /**
     * 候选核实仅返回两个布尔值，列来自同版普通表；绝不返回原始行。
     */
    String memberStatement(Basis basis, Field field, boolean mysql, String database) {
        return memberStatement(basis, field, mysql, database, false);
    }

    /** 名录同名行只核实是否存在第二条，不返回计数、标识或任何候选原文。 */
    String memberStatement(Basis basis, Field field, boolean mysql, String database, boolean directory) {
        checkField(basis, field);
        var column = QueryCorpus.confirmedColumn(basis, field);
        if (column == null
                || basis.fact("COLUMN", column.columnId()) == null
                || !column.nativeType()
                        .toLowerCase(Locale.ROOT)
                        .matches("(varchar|char|text|nvarchar|character varying).*")) {
            throw QueryFailure.knowledge();
        }
        String predicate = "EXISTS (SELECT 1 FROM " + sqlTable(basis, field.table(), mysql, database) + " WHERE "
                + quote(field.column(), mysql) + " = ?)";
        var statement = "SELECT " + predicate + ", " + predicate;
        if (directory) {
            // 两种数据库均按原列比较，只读取判断重名所需的第二行。
            var duplicate = "EXISTS (SELECT 1 FROM " + sqlTable(basis, field.table(), mysql, database) + " WHERE "
                    + quote(field.column(), mysql) + " = ? LIMIT 1 OFFSET 1)";
            statement += ", " + duplicate + ", " + duplicate;
        }
        return statement;
    }

    /**
     * 明细表头与可读说明共用已确认的短业务名称。
     */
    private QueryColumnVO detailColumn(Basis basis, Field field) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
        if (fact == null) {
            // 缺少治理名称时保留目录中的实际列名。
            return new QueryColumnVO(field.column(), field.column());
        }
        String name = fact.getContent().path("businessName").asString("").strip();
        if (name.isBlank()) {
            // 发布索引中的字段标签仍来自同版确认依据。
            name = Objects.toString(fact.getLabel(), "").strip();
        }
        return new QueryColumnVO(field.column(), name.isBlank() ? field.column() : name);
    }

    /**
     * 运算结构只来自服务端允许的语法。
     */
    private String aggregate(String operation, List<String> fields, Integer factor) {
        var first = fields.get(0);
        return switch (operation) {
            case "COUNT_DISTINCT" -> "COUNT(DISTINCT " + first + ")";
            case "FIELD_AVG", "FIELD_MIN", "FIELD_MAX", "FIELD_COUNT" -> FIELD_OPERATIONS.get(operation) + "(" + first
                    + ")";
            case "FIELD_COUNT_DISTINCT" -> "COUNT(DISTINCT " + first + ")";
            case "SUM", "FIELD_SUM" -> "SUM(" + first + ")";
            case "SUM_DIFFERENCE" -> "SUM(" + first + " - " + fields.get(1) + ")";
            case "SUM_PRODUCT" -> "SUM(1.0 * " + first + " * " + fields.get(1) + ")";
            case "SUM_RATIO" -> ratio("SUM(" + first + ")", "CAST(SUM(" + fields.get(1) + ") AS DECIMAL(65, 12))");
            case "SUM_PER_DISTINCT" -> {
                // 空键不计入分母，该行也不能为分子贡献度量。
                var key = fields.get(1);
                yield ratio(
                        "SUM(CASE WHEN " + key + " IS NOT NULL THEN " + first + " END)", "COUNT(DISTINCT " + key + ")");
            }
            case "COUNT_SHARE" -> {
                // 相同去重键、相同外层范围，只在分子中绑定已确认取值。
                var scale = Integer.toString(factor == null ? 100 : factor) + ".0";
                yield ratio(
                        "COUNT(DISTINCT CASE WHEN " + fields.get(1) + " = ? THEN " + first + " END) * " + scale,
                        "COUNT(DISTINCT " + first + ")");
            }
            default -> throw QueryFailure.knowledge();
        };
    }

    /**
     * 两种数据库均用十进制除法，最终结果保留两位，空集或零分母不返回伪造的零。
     */
    private String ratio(String numerator, String denominator) {
        return "ROUND(CAST(" + numerator + " AS DECIMAL(65, 12)) * 1.0 / NULLIF(" + denominator + ", 0), 2)";
    }

    /**
     * 只拼接数据库返回的真实库／模式和表标识。
     */
    private String sqlTable(Basis basis, String name, boolean mysql, String database) {
        var object = basis.tables().get(name).entry().observation().structure().object();
        if (!QueryCorpus.ordinaryTable(basis, name)) {
            // 首条链路只编译可直接证明血缘的普通表。
            throw new QueryFailure("OUT_OF_SCOPE");
        }
        return quote(mysql ? database : object.schema(), mysql) + "." + quote(object.name(), mysql);
    }

    /**
     * 模型提议已与真实目录逐项相等，别名由服务端生成。
     */
    private String sqlField(Field field, Map<String, String> aliases, boolean mysql) {
        return aliases.get(field.table()) + "." + quote(field.column(), mysql);
    }

    /**
     * 适配当前源的标识引用字符。
     */
    private String quote(String name, boolean mysql) {
        String mark = mysql ? "\u0060" : "\"";
        return mark + name.replace(mark, mark + mark) + mark;
    }

    /**
     * 将受控条件映射到明确的日期、数字或文本参数。
     */
    private static Object parameter(String type, String value) {
        String nativeType = type.toLowerCase(Locale.ROOT);
        try {
            if (nativeType.equals("date")) {
                return LocalDate.parse(value);
            }
            if (nativeType.matches(
                    "(tinyint|smallint|mediumint|int|integer|bigint|decimal|numeric|double|float|real).*")) {
                var number = new BigDecimal(value).stripTrailingZeros();
                if (number.precision() > 65 || Math.abs((long) number.scale()) > 65) {
                    // 控制 JDBC 参数展开的上限，拒绝不适用于有限查询的数量级。
                    throw QueryFailure.invalidParameter();
                }
                return number;
            }
            if (nativeType.matches("(char|varchar|character|text|enum).*")) {
                return value;
            }
        } catch (IllegalArgumentException | DateTimeException invalid) {
            // 参数不能被数据库自动截断或解释成另一种业务条件。
            throw QueryFailure.invalidParameter();
        }
        throw QueryFailure.knowledge();
    }

    /**
     * 两个同版标量分支各自走完整编译。只合并标量，绝不直接连接明细。
     */
    private Compiled aggregateBranches(Basis basis, Plan plan, boolean mysql, String database) {
        if (!Set.of("TOTAL_RATIO", "TOTAL_DIFFERENCE").contains(plan.operation())
                || plan.operands().size() != 2
                || plan.fields().size() != 2
                || plan.grouping() != null
                || plan.time() != null
                || plan.factor() != null
                || !plan.filters().isEmpty()
                || plan.unit() == null
                || !MetricRules.validUnit(plan.unit())) {
            throw QueryFailure.knowledge();
        }
        var sql = new ArrayList<String>();
        var parameters = new ArrayList<Object>();
        var projection = new LinkedHashSet<Field>();
        var tables = new LinkedHashSet<String>();
        var usage = new QueryUsage.Capture(basis);
        var first = plan.operands().get(0).time();
        for (var leaf : plan.operands()) {
            // 分支限单表、相同期间、单值聚合，禁止多行、明细、未知单位和不完整固定条件。
            if (first == null
                    || leaf.time() == null
                    || leaf.unit() == null
                    || leaf.metric() == null
                    || leaf.metric().isBlank()
                    || leaf.filters() == null
                    || leaf.field() == null
                    || !leaf.field().equals(plan.fields().get(sql.size()))
                    || !Set.of("SUM", "COUNT_DISTINCT").contains(leaf.operation())
                    || !Set.of("DAY", "RANGE").contains(leaf.time().mode())
                    || !Objects.equals(first.start(), leaf.time().start())
                    || !Objects.equals(first.end(), leaf.time().end())
                    || !leaf.field().table().equals(leaf.time().field().table())
                    || leaf.filters().stream()
                            .anyMatch(
                                    c -> !c.field().table().equals(leaf.field().table()))) {
                throw QueryFailure.knowledge();
            }
            var branch = new Plan(
                    "READY",
                    null,
                    plan.binding(),
                    leaf.operation(),
                    leaf.metric(),
                    leaf.unit(),
                    List.of(leaf.field()),
                    leaf.filters(),
                    leaf.time());
            if (!provenFixedFilters(basis, branch).equals(leaf.filters())
                    || !applyMetricFilters(basis, branch).equals(branch)) {
                throw QueryFailure.knowledge();
            }
            var result = compile(basis, branch, mysql, database);
            if (result.columns().size() != 1
                    || result.verifiesUnit()
                    || !result.joinKeys().isEmpty()
                    || !leaf.unit().equals(result.unit())) {
                throw QueryFailure.knowledge();
            }
            // 汇总分支与最终查询共享授权、列血缘和只读派发记录。
            sql.add("(" + result.sql() + ")");
            parameters.addAll(result.parameters());
            projection.addAll(result.projection());
            tables.add(leaf.field().table());
            usage.fact(metric(basis, branch));
            usage.field(leaf.field(), "COMPUTE");
            usage.field(leaf.time().field(), "FILTER");
            for (var filter : leaf.filters()) {
                usage.field(filter.field(), "FILTER");
            }
        }
        String expression = "TOTAL_RATIO".equals(plan.operation())
                ? "1.0 * " + sql.get(0) + " / NULLIF(" + sql.get(1) + ", 0)"
                : sql.get(0) + " - " + sql.get(1);
        return new Compiled(
                "SELECT " + expression,
                parameters,
                List.of(new QueryColumnVO("value", "临时计算")),
                List.copyOf(projection),
                plan.unit(),
                "两个正式指标分别汇总后计算。",
                false,
                null,
                usage.finish(tables),
                Set.of());
    }

    /**
     * 受控 CTE 使用固定列名和分支编号。各分支调用原有授权、公式、日期及关联核验。
     */
    private Compiled analysisInput(Basis basis, Plan plan, boolean mysql, String database) {
        var program = plan.program();
        var leaves = plan.operands();
        if (!"ANALYSIS".equals(plan.operation())
                || leaves == null
                || leaves.isEmpty()
                || leaves.size() > 4
                || leaves.size() != plan.fields().size()
                || program.sources().size() != leaves.size()
                || program.steps().isEmpty()
                || program.steps().size() > 24
                || !Set.of("DAY", "MONTH", "TOTAL").contains(program.period())
                || plan.time() != null
                || plan.factor() != null
                || plan.unit() == null
                || plan.unit().length() > 32
                || plan.grouping() != null
                        && (plan.grouping().limit() != null || plan.grouping().order() != null)) {
            throw QueryFailure.knowledge();
        }
        var capture = new QueryUsage.Capture(basis);
        var projection = new LinkedHashSet<Field>();
        var tables = new LinkedHashSet<String>();
        var keys = new LinkedHashSet<Set<Field>>();
        var parameters = new ArrayList<Object>();
        var definitions = new ArrayList<String>();
        var outputs = new ArrayList<String>();
        boolean timed = !"TOTAL".equals(program.period());
        boolean grouped = plan.grouping() != null;
        for (int i = 0; i < leaves.size(); i++) {
            // 日期和业务维度由已核实的结构决定，禁止分支擅自更换度量。
            var leaf = leaves.get(i);
            if (leaf == null
                    || !Objects.equals(leaf.field(), plan.fields().get(i))
                    || !Objects.equals(leaf.metric(), program.sources().get(i))
                    || !Set.of("SUM", "COUNT_DISTINCT").contains(leaf.operation())
                    || leaf.time() == null
                    || leaf.filters() == null
                    || leaf.unit() == null
                    || !(timed
                            ? "TREND".equals(leaf.time().mode())
                            : Set.of("RANGE", "DAY").contains(leaf.time().mode()))
                    || !Objects.equals(leaves.get(0).time().start(), leaf.time().start())
                    || !Objects.equals(leaves.get(0).time().end(), leaf.time().end())) {
                throw QueryFailure.knowledge();
            }
            var branch = new Plan(
                    "READY",
                    null,
                    plan.binding(),
                    leaf.operation(),
                    leaf.metric(),
                    leaf.unit(),
                    List.of(leaf.field()),
                    leaf.filters(),
                    leaf.time(),
                    plan.grouping());
            var allowed = new ArrayList<>(plan.filters());
            allowed.addAll(provenFixedFilters(basis, branch));
            if (!leaf.filters().containsAll(plan.filters())
                    || !allowed.containsAll(leaf.filters())
                    || !applyMetricFilters(basis, branch).equals(branch)) {
                throw QueryFailure.knowledge();
            }
            var part = compileLeaf(basis, branch, mysql, database, "MONTH".equals(program.period()));
            if (part.verifiesUnit()
                    || !leaf.unit().equals(part.unit())
                    || part.columns().size() != 1 + (timed ? 1 : 0) + (grouped ? 1 : 0)) {
                throw QueryFailure.knowledge();
            }
            capture.include(part.usage(), tables);
            projection.addAll(part.projection());
            keys.addAll(part.joinKeys());
            parameters.addAll(part.parameters());
            String name = "agg" + i;
            definitions.add(name + "(" + (timed ? "period_key, " : "") + (grouped ? "member_key, " : "")
                    + "metric_value) AS (" + part.sql() + ")");
            outputs.add("SELECT " + i + ", " + (timed ? "period_key" : "NULL") + ", "
                    + (grouped ? "member_key" : "NULL") + ", metric_value FROM " + name);
        }
        var columns = List.of(
                new QueryColumnVO("source", "分支"),
                new QueryColumnVO("period", "期间"),
                new QueryColumnVO("member", "分组"),
                new QueryColumnVO("value", "数值"));
        return new Compiled(
                "WITH " + String.join(", ", definitions) + " " + String.join(" UNION ALL ", outputs),
                parameters,
                columns,
                List.copyOf(projection),
                plan.unit(),
                "已确认指标按相同观察窗口分别汇总后计算。",
                false,
                null,
                capture.finish(tables),
                Set.copyOf(keys));
    }

    /**
     * 按 Python 绑定的已确认时钟和有界日历生成查询。只接受一张物理表，任何键重复都由汇总事实暴露。
     */
    private Compiled temporalInput(Basis basis, Plan plan, boolean mysql, String database) {
        var time = plan.time();
        if (time == null
                || plan.fields() == null
                || plan.fields().size() < 3
                || plan.fields().size() > 4
                || plan.grouping() != null
                || !plan.filters().isEmpty()
                || plan.factor() != null
                || plan.operands() != null
                || plan.program() != null
                || plan.unit() == null
                || !MetricRules.validUnit(plan.unit())) {
            throw QueryFailure.knowledge();
        }
        var fields = plan.fields();
        var value = fields.get(0);
        var table = value.table();
        var usage = new QueryUsage.Capture(basis);
        var roles = new ArrayList<String>();
        for (var f : fields) {
            // 所有时间、标识和度量列都要求同一版正式引用，参数不得改变物理表。
            checkField(basis, f);
            var column = QueryCorpus.confirmedColumn(basis, f);
            var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
            if (!f.table().equals(table) || fact == null) {
                throw QueryFailure.knowledge();
            }
            if (f.equals(value)
                    && (!plan.unit().equals(fact.getContent().path("unit").asString(""))
                            || !column.nativeType()
                                    .toLowerCase(Locale.ROOT)
                                    .matches(
                                            "(tinyint|smallint|mediumint|int|integer|bigint|decimal|numeric|double|float|real).*"))) {
                throw QueryFailure.knowledge();
            }
            roles.add(fact.getContent().path("usageRule").asString(""));
            usage.field(f, "COMPUTE");
        }
        if (!time.field().equals(fields.get(2)) || !QueryCorpus.isDateField(basis, time.field())) {
            throw QueryFailure.knowledge();
        }
        var start = parseDay(time.start());
        var end = parseDay(time.end());
        if (end.isBefore(start) || ChronoUnit.DAYS.between(start, end) > 365) {
            throw QueryFailure.resource();
        }
        String observed = "a." + quote(fields.get(2).column(), mysql);
        String on;
        if ("SNAPSHOT".equals(time.mode()) && roles.equals(List.of("SNAPSHOT", "ENTITY_KEY", "OBSERVED_DAY"))) {
            // 快照必须命中观察日。
            on = observed + " = d.day_key";
        } else if ("VERSION".equals(time.mode())
                && roles.equals(List.of("VERSION", "ENTITY_KEY", "VALID_FROM", "VALID_TO"))
                && QueryCorpus.isDateField(basis, fields.get(3))) {
            // 区间左闭右开，失效日为空代表尚未失效。
            String until = "a." + quote(fields.get(3).column(), mysql);
            on = observed + " <= d.day_key AND (" + until + " IS NULL OR " + until + " > d.day_key)";
        } else if ("DELTA".equals(time.mode()) && roles.equals(List.of("DELTA", "ENTITY_KEY", "EVENT_DAY"))) {
            // 仅接受已确认从期初到观察日完整的增减流水。键按事件去重核实。
            on = observed + " <= d.day_key";
        } else {
            throw QueryFailure.knowledge();
        }
        var days = new ArrayList<String>();
        var parameters = new ArrayList<Object>();
        var first = "STATE_END".equals(plan.operation()) ? end : start;
        for (var day = first; !day.isAfter(end); day = day.plusDays(1)) {
            // 闭区间按占位符传入，不拼接任何日期文本。
            days.add("SELECT CAST(? AS DATE) AS day_key");
            parameters.add(day);
            if (day.equals(end)) {
                break;
            }
        }
        String amount = "a." + quote(value.column(), mysql);
        String identity = "a." + quote(fields.get(1).column(), mysql);
        String sql = "SELECT d.day_key, SUM(" + amount + "), CASE WHEN COUNT(*)=COUNT(DISTINCT " + identity
                + ") AND COUNT(*)=COUNT("
                + amount + ") THEN 1 ELSE 0 END FROM (" + String.join(" UNION ALL ", days) + ") d LEFT JOIN "
                + sqlTable(basis, table, mysql, database) + " a ON " + on + " GROUP BY d.day_key ORDER BY d.day_key";
        return new Compiled(
                sql,
                parameters,
                List.of(
                        new QueryColumnVO("date", "观察日"),
                        new QueryColumnVO("value", "余额"),
                        new QueryColumnVO("valid", "完整性")),
                List.copyOf(fields),
                plan.unit(),
                "按获准的日期与状态定义核对。",
                false,
                null,
                usage.finish(List.of(table)),
                Set.of());
    }
}
