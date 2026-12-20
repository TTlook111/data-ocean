package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.MetricFormula;
import com.dataocean.module.governance.service.MetricRules;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QuerySeriesWindowVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryJoinPath.Relation;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.QueryGoal;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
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
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 把经治理的有限关系和运算编译为参数化只读 SQL，任何模型文本都不成为 SQL。
 */
final class QuerySql {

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
            Set<Set<Field>> joinKeys) {}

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
            2);

    /**
     * 指标修订把可执行规则存为固定 JSON，编译时按明确类型读取。
     */
    private static final JsonMapper RULES_JSON = JsonMapper.builder().build();

    /**
     * 核对原话是否允许采用具体日期，日期值仍由独立语义节点核对。
     */
    private static final Pattern REQUESTED_DATE = Pattern.compile(
            """
            (?ix)
            (?<!\\d)\\d{4}[-/.]\\d{1,2}(?:[-/.]\\d{1,2})?(?!\\d)
            | (?<![\\w-])\\d{1,2}[-/]\\d{1,2}(?![\\d-])
            | (?<![\\w-])[0-9０-９〇零一二两三四五六七八九十]{1,4}\\s*(?:年|月(?!奶)|日)
            | 昨[天日]|前天|[前去]年|明[天日]|后天|[上下这本]周|[上下这]个星期|[上下这本](?:个)?月|[上下这本]季|本年|今年|[月年][初末]|月底|季度
            | (?:周|星期)[一二三四五六日天]
            | (?:最近|过去|近|前|后|接下来)\\s*[零一二两三四五六七八九十百\\d]+\\s*(?:天|日|周|个?月|年)
            | yesterday|tomorrow|\\b(?:last|next|this|past)\\s+(?:\\d+\\s+)?(?:days?|weeks?|months?|years?)\\b
            """);

    /**
     * 沿用旧日期需要本题明示，并且冻结上下文中有已验证轮次。
     */
    private static final Pattern REFERENCED_DATE =
            Pattern.compile("(?:同一|相同|原|之前的|上次的|刚才的)(?:天|日期|业务日|时间段|日期区间)|时间不变|日期不变|还是那天");

    /**
     * 已确认只修改部分条件时，日期也属于原来条件；本轮有新时间要求则新时间优先。
     */
    private static final Pattern UNCHANGED_CONDITIONS = Pattern.compile("(?:其他|其余|剩下的)条件(?:照旧|沿用|一样|不变)");

    /**
     * 明确当前时间的表达不再沿用上轮日期。
     */
    private static final Pattern CURRENT_DAY = Pattern.compile("今天|今日|当天|本日|现在|当前|实时");

    /**
     * 只有用户明确要求逐日输出才按日分组，普通月度聚合返回一个合计。
     */
    private static final Pattern DAILY_BREAKDOWN = Pattern.compile("每天|每日|逐日|按天|按日|走势|趋势|折线");

    /**
     * 日期绑定与分组复核使用同一份逐日输出判据。
     */
    static boolean requestsDailyBreakdown(String question) {
        return DAILY_BREAKDOWN.matcher(question).find();
    }

    /**
     * 用户明确要求把整个时间窗口汇总为一个结果。
     */
    private static final Pattern WINDOW_TOTAL = Pattern.compile("合计|汇总|累计|总共|一共|总计|总[额量数]");

    /**
     * 明确的上文指代允许核对前轮已执行的参数。
     */
    private static final Pattern CONDITION_CONTINUATION =
            Pattern.compile("这个|那个|这款|那款|那件|同一|同款|同样|继续|刚才|上一轮|原来|[前后上下][一1]天");

    /**
     * 两列求和提议仍要通过既有相减指标的逐字段验证和独立语义核对。
     */
    static Plan normalize(Plan plan) {
        return normalize(plan, false);
    }

    /**
     * 已有原话条件时在绑定后再核对剩余模型过滤，便于去掉对用户条件的重复表达。
     */
    static Plan normalize(Plan plan, boolean deferFilterValidation) {
        if (!deferFilterValidation
                && plan.filters() != null
                && plan.filters().stream()
                        .anyMatch(filter ->
                                filter != null && (filter.excluded() || Boolean.TRUE.equals(filter.member())))) {
            // 规划模型不得自行声明排除或集合范围，用户条件由 Java 另行绑定。
            throw QueryFailure.knowledge();
        }
        if ("SUM".equals(plan.operation())
                && plan.fields() != null
                && plan.fields().size() == 2
                && !includesGroupingField(plan)) {
            return new Plan(
                    plan.decision(),
                    plan.clarification(),
                    plan.binding(),
                    "SUM_DIFFERENCE",
                    plan.metric(),
                    plan.unit(),
                    plan.fields(),
                    plan.filters(),
                    plan.time(),
                    plan.grouping());
        }
        return plan;
    }

    /**
     * 模型遗漏聚合字段或把分组列放进公式时，只根据已选发布中唯一的同名指标恢复计算列。
     */
    Plan completeMetricFields(Plan plan, List<Basis> bases) {
        if (plan == null
                || !"READY".equals(plan.decision())
                || plan.operation() == null
                || !ARITY.containsKey(plan.operation())
                || plan.metric() == null
                || plan.metric().isBlank()) {
            // 明细、非执行提议及未指定指标的提议继续由原规则处理。
            return plan;
        }
        boolean supplied = plan.fields() != null && !plan.fields().isEmpty() && !includesGroupingField(plan);
        if (supplied && !"SUM_RATIO".equals(plan.operation())) {
            // 仅汇总比值存在把去重键误作为求和权重的情形。
            return plan;
        }
        var selected = bases.stream()
                .filter(basis -> basis.binding() != null
                        && Ids.text(basis.binding().id()).equals(plan.binding()))
                .toList();
        var metrics = selected.stream()
                .flatMap(basis -> basis.facts().values().stream())
                .filter(fact -> "METRIC".equals(fact.getTarget().getKind())
                        && plan.metric().equals(fact.getLabel()))
                .toList();
        if (metrics.isEmpty()
                || metrics.stream()
                                .map(GovernanceFactVO::getRevisionId)
                                .distinct()
                                .count()
                        != 1) {
            // 同一指标修订可见于多个片段，多个不同修订则不能凭排序选择。
            return plan;
        }
        var metric = metrics.get(0);
        var formula = MetricFormula.parse(metric.getContent().path("rule").asText());
        if (formula == null) {
            return plan;
        }
        // 提议将去重键当作权重时，只能按同名唯一修订、完全相同的有序输入恢复分母。
        boolean distinctDenominator =
                "SUM_RATIO".equals(plan.operation()) && "SUM_PER_DISTINCT".equals(formula.operation());
        if (!distinctDenominator && !plan.operation().equals(formula.operation())) {
            return plan;
        }
        var inputs = selected.stream()
                .filter(basis -> basis.facts().values().stream()
                        .anyMatch(fact -> metric.getRevisionId().equals(fact.getRevisionId())))
                .map(basis -> confirmedMetricFields(basis, metric, formula))
                .filter(fields -> !fields.isEmpty())
                .distinct()
                .toList();
        if (inputs.size() != 1) {
            // 只有唯一有完整来源依据的有序字段集合才能进入后续核验。
            return plan;
        }
        var confirmed = inputs.get(0);
        if (distinctDenominator && !confirmed.equals(plan.fields())) {
            // 缺少输入、倒置分子分母或另选列时，不替模型补写另一种运算。
            return plan;
        }
        if (supplied && !distinctDenominator) {
            // 已提供的汇总权重仍须逐列核验，不能被已确认字段覆盖。
            return plan;
        }
        if (includesGroupingField(plan)) {
            // 只移除误填的分组列。已给出的其他计算字段须与实际公式一致。
            var dimension = plan.grouping().field();
            var proposed = plan.fields().stream()
                    .filter(field -> !dimension.equals(field))
                    .toList();
            if (confirmed.contains(dimension) || !proposed.isEmpty() && !proposed.equals(confirmed)) {
                // 分组列本身也是公式输入或另有计算冲突时，沿用正常校验。
                return plan;
            }
        }
        return new Plan(
                plan.decision(),
                plan.clarification(),
                plan.binding(),
                formula.operation(),
                plan.metric(),
                plan.unit(),
                confirmed,
                plan.filters(),
                plan.time(),
                plan.grouping());
    }

    /**
     * 检查模型是否把同一个物理列同时放入计算与结果分组。
     */
    private static boolean includesGroupingField(Plan plan) {
        return plan.grouping() != null
                && plan.grouping().field() != null
                && plan.fields() != null
                && plan.fields().contains(plan.grouping().field());
    }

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
     * 仅为已确认需要业务日期的指标补默认值，显式筛选沿用原条件。
     */
    Plan resolveTime(Basis basis, Plan plan, LocalDate today, String question, boolean hasHistory) {
        return resolveTime(basis, plan, today, question, hasHistory, QueryDates.requestedDay(question, today));
    }

    /**
     * 采用从原问题与补充解析的独立日期，再核对候选时间条件。
     */
    Plan resolveTime(
            Basis basis, Plan plan, LocalDate today, String question, boolean hasHistory, LocalDate requestedDay) {
        return resolveTimeWithDates(
                basis,
                plan,
                today,
                question,
                hasHistory,
                new QueryDates.DateSelection(
                        requestedDay,
                        requestedDay == null ? QueryDates.abbreviatedDayRange(question) : null,
                        requestedDay == null ? QueryDates.requestedMonth(question, today) : null));
    }

    /**
     * 使用原轮冻结规则得出的日期输入，恢复不会重解已经派发的日期。
     */
    Plan resolveTimeWithDates(
            Basis basis,
            Plan plan,
            LocalDate today,
            String question,
            boolean hasHistory,
            QueryDates.DateSelection dates) {
        if (plan.operation() == null
                || plan.filters() == null
                || plan.filters().stream()
                        .anyMatch(filter -> filter == null || filter.field() == null || filter.value() == null)) {
            throw QueryFailure.knowledge();
        }
        var requestedDay = dates.day();
        var businessDay = businessDate(basis, plan);
        plan = dateInputs(basis, plan, question, hasHistory, dates);
        var comparison = dates.calendar() != null
                ? dates.calendar().comparison()
                : requestedDay == null ? QueryDates.monthComparison(question, today) : null;
        if (comparison != null) {
            // 问题要求分别比较两个月，草案的连续区间不能变成一次合计。
            if (businessDay == null || !ARITY.containsKey(plan.operation())) {
                throw QueryFailure.knowledge();
            }
            var filters = plan.filters().stream()
                    .filter(filter -> !businessDay.equals(filter.field()))
                    .toList();
            return withTime(plan, filters, comparison.bind(businessDay));
        }
        var month = requestedDay == null ? dates.month() : null;
        if (businessDay != null && month != null) {
            // 自然月由用户指代和请求时刻确定；业务日期列来自指标确认修订。
            var filters = plan.filters().stream()
                    .filter(filter -> !businessDay.equals(filter.field()))
                    .toList();
            // 快照类指标默认不跨日累加；明确的累计要求或已核验的合计计划才输出单值。
            boolean total = plan.grouping() != null
                    || (dates.calendar() != null
                            ? dates.calendar().total()
                            : WINDOW_TOTAL.matcher(question).find())
                    || plan.time() != null && "RANGE".equals(plan.time().mode());
            var mode = total && !dates.daily(question) ? "RANGE" : "TREND";
            return withTime(
                    plan,
                    filters,
                    new TimeSelection(
                            businessDay,
                            mode,
                            month.atDay(1).toString(),
                            month.atEndOfMonth().toString(),
                            false));
        }
        var time = plan.time();
        var range = ARITY.containsKey(plan.operation()) ? dates.range() : null;
        if (range != null) {
            // 保留用户明确指定的日期列，能否用于指标由后续编译核对。
            var date = time != null && (businessDay == null || mentionsField(basis, question, time.field()))
                    ? time.field()
                    : businessDay;
            if (date == null || !QueryCorpus.isDateField(basis, date)) {
                throw QueryFailure.knowledge();
            }
            var filters = plan.filters().stream()
                    .filter(filter -> !date.equals(filter.field()))
                    .toList();
            var mode = dates.daily(question) || time != null && "TREND".equals(time.mode()) ? "TREND" : "RANGE";
            var selection = new TimeSelection(
                    date, mode, range.start().toString(), range.end().toString(), false);
            var resolved = withTime(plan, filters, selection);
            return withTime(resolved, filters, resolvePeriod(basis, resolved, selection, today));
        }
        if (requestedDay != null) {
            // 绑定用户原话中唯一的日历日期，模型只提供候选结构。
            var date = time == null ? businessDay : time.field();
            if (date == null) {
                // 明细计划可用唯一的已确认日期筛选列承接用户所给日期。
                var fields = plan.filters().stream()
                        .map(Condition::field)
                        .filter(field -> QueryCorpus.isDateField(basis, field))
                        .distinct()
                        .toList();
                date = fields.size() == 1 ? fields.get(0) : null;
            }
            if (date != null && QueryCorpus.isDateField(basis, date)) {
                // 同列的模型日期条件全部替换成已确认日，保留其他筛选。
                var field = date;
                var filters = plan.filters().stream()
                        .filter(filter -> !field.equals(filter.field()))
                        .toList();
                String day = requestedDay.toString();
                var selection = new TimeSelection(field, timeMode(time), day, day, false);
                var resolved = withTime(plan, filters, selection);
                return withTime(resolved, filters, resolvePeriod(basis, resolved, selection, today));
            }
        }
        var selected = plan.time();
        if (selected == null
                && businessDay != null
                && plan.filters().stream().noneMatch(filter -> businessDay.equals(filter.field()))) {
            // 允许早期计划用等值日期条件，已经声明的业务日不再补一次。
            selected = new TimeSelection(businessDay, "DAY", null, null, null);
        }
        if (selected == null) {
            return plan;
        }
        return withTime(plan, plan.filters(), resolvePeriod(basis, plan, selected, today));
    }

    /**
     * 仅保留实际提出的日期输入。候选各自的业务日默认值在此之后计算。
     */
    Plan dateInputs(Basis basis, Plan plan, String question, boolean hasHistory, QueryDates.DateSelection dates) {
        var requestedDay = dates.day();
        if (requestedDay != null) {
            // 原话明确点出日期列时，以该列替换模型猜测的列。
            var namedDates = basis.labels().keySet().stream()
                    .filter(field -> QueryCorpus.isDateField(basis, field) && mentionsField(basis, question, field))
                    .toList();
            if (namedDates.size() == 1) {
                return withTime(
                        plan,
                        plan.filters(),
                        new TimeSelection(
                                namedDates.get(0),
                                timeMode(plan.time()),
                                requestedDay.toString(),
                                requestedDay.toString(),
                                false));
            }
        } else if (plan.filters() != null
                && (dates.calendar() == null
                        ? !hasDateSelection(question)
                                && !(hasHistory
                                        && REFERENCED_DATE.matcher(question).find())
                        : dates.calendar().kind() == QueryCalendar.Kind.NONE)) {
            // 没有实际日期要求时，清除猜测的筛选和单日列，趋势仍保留其分组列。
            var filters = plan.filters().stream()
                    .filter(filter -> filter == null || !QueryCorpus.isDateField(basis, filter.field()))
                    .toList();
            var time = plan.time();
            var trend = time != null && "TREND".equals(time.mode())
                    ? new TimeSelection(time.field(), "TREND", null, null, null)
                    : null;
            return withTime(plan, filters, trend);
        }
        return plan;
    }

    /**
     * 业务日期只取已确认执行规则中的稳定 DATE 列，缺少完整证据的指标不跨日执行。
     */
    private Field businessDate(Basis basis, Plan plan) {
        if (!ARITY.containsKey(plan.operation())) {
            // 明细和普通实时字段保持其原有查询范围。
            return null;
        }
        var rules = metricRules(basis, metric(basis, plan), plan.metric());
        return "BUSINESS_DAY".equals(rules.getDateMode()) ? basis.fields().get(rules.getDateFieldId()) : null;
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
     * 其他发布自行应用其固定条件。只保留用户可核实的条件和其它实际输入。
     */
    Plan independentBindingFilters(Basis basis, Plan plan, String question) {
        if (plan.filters() == null || plan.filters().isEmpty()) {
            // 原计划没有筛选时可直接比较。
            return plan;
        }
        var fixed = provenFixedFilters(basis, plan);
        if (fixed.isEmpty()) {
            // 只删除能对账到当前发布的固定值。
            return plan;
        }
        try {
            var values = fixed.stream().collect(Collectors.toMap(Condition::field, value -> bindFilter(basis, value)));
            var filters = plan.filters().stream()
                    .filter(filter -> filter == null
                            || !values.containsKey(filter.field())
                            || filter.value() == null
                            || !values.get(filter.field()).equals(bindFilter(basis, filter))
                            || requestedFilter(basis, filter, question)
                            || mentionsMappedValue(basis, filter, question))
                    .toList();
            return withTime(plan, filters, plan.time());
        } catch (QueryFailure invalid) {
            // 输入绑定失败时由原编译流程识别并走参数修复，保留原提议。
            return plan;
        }
    }

    /**
     * 只认当前列确认修订里能够唯一指向请求取值的业务词。
     */
    private boolean mentionsMappedValue(Basis basis, Condition filter, String question) {
        return mappedCodes(basis, filter.field(), question).equals(Set.of(filter.value()));
    }

    /**
     * 保留同一短语指向的全部治理编码。冲突不能靠选第一个匹配项消解。
     */
    private Set<String> mappedCodes(Basis basis, Field field, String question) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
        if (fact == null || !fact.getContent().path("valueMappings").isArray()) {
            // 没有审核过的值对照时，不能用指标说明猜测用户指定了哪个值。
            return Set.of();
        }
        boolean namesField = mentionsField(basis, question, field);
        var mentioned = new LinkedHashSet<String>();
        for (var value : fact.getContent().path("valueMappings")) {
            if (Stream.concat(Stream.of(value.path("meaning").asText()), QueryAliases.names(value))
                    .anyMatch(name ->
                            (namesField || !QueryAliases.numericLiteral(name)) && mentionsText(question, name))) {
                // 同时出现多个不同业务值时保留歧义。
                mentioned.add(value.path("code").asText());
            }
        }
        return mentioned;
    }

    /**
     * 已编译的占比必须有独立的分子依据。公共条件由筛选校验负责，去重键与两端字段由公式编译负责。
     */
    void requireShareEvidence(Basis basis, Plan plan, String question, QueryGoal goal) {
        var subset = goal == null ? null : goal.subset();
        var population = goal == null ? null : goal.population();
        if (!"COUNT_SHARE".equals(plan.operation())) {
            if (subset != null || population != null) {
                // 已明确的占比不能退化成数量或另一个聚合。
                throw QueryFailure.knowledge();
            }
            return;
        }
        var fact = metric(basis, plan);
        var field = plan.fields().get(1);
        if (population != null
                && (!question.contains(population)
                        || !mappedCodes(basis, field, population).isEmpty())) {
            // 当前公式以所有状态为分母，不接受在分母内另选分子条件列的某个状态。
            throw QueryFailure.knowledge();
        }
        if (approvedSubset(basis, plan, fact, question, subset) == null) {
            // 缺少映射或只证明了另一个状态时，语义模型无权覆盖拒绝决定。
            throw QueryFailure.knowledge();
        }
    }

    /**
     * 分子只有一个等值谓词，原值及已确认别名均须唯一匹配。
     */
    private Condition approvedSubset(Basis basis, Plan plan, GovernanceFactVO fact, String question, String text) {
        var formula = MetricFormula.parse(fact.getContent().path("rule").asText());
        var field = plan.fields().get(1);
        var condition = new Condition(field, formula.subsetValue());
        if (mappedCodes(basis, field, question).stream().anyMatch(code -> !code.equals(condition.value()))) {
            // 同一状态列还有其他已确认取值，单等式分子无法证明用户要求的并集或不同总体。
            return null;
        }
        if (text == null) {
            // 只有用户明确点名确切的发布指标时才允许省略状态。
            return mentionsText(question, fact.getLabel()) ? condition : null;
        }
        if (!mentionsText(question, text)) {
            return null;
        }
        // 按完整业务值核对，禁止在否定或并列状态内部截取能匹配的短名称。
        var matches = QueryRequestedScope.governedValues(basis, text).stream()
                .filter(candidate -> field.equals(candidate.field()))
                .toList();
        if (matches.isEmpty()) {
            // 用户直接写出公式编码时不依赖中文别名。
            return text.equals(condition.value()) ? condition : null;
        }
        return matches.equals(List.of(condition)) ? condition : null;
    }

    /**
     * 模型有时重复提交分子等值条件。仅剔除由原话、同版编码映射和正式公式共同证明的重复项。
     */
    Plan separateSubset(Basis basis, Plan plan, String question, QueryGoal goal) {
        if (!"COUNT_SHARE".equals(plan.operation()) || goal == null || plan.filters() == null) {
            return plan;
        }
        var fact = metric(basis, plan);
        var subset = approvedSubset(basis, plan, fact, question, goal.subset());
        if (subset == null) {
            // 不能证明是分子重复项时，不剔除任何条件。
            return plan;
        }
        var filters = new ArrayList<Condition>();
        for (var filter : plan.filters()) {
            if (filter == null || !subset.field().equals(filter.field())) {
                // 其他维度保留原值；非法条件仍由统一校验拒绝。
                filters.add(filter);
                continue;
            }
            if (filter.excluded() || !subset.value().equals(filter.value())) {
                // 不能用分子取值替换其他状态或抹掉用户排除条件。
                throw QueryFailure.knowledge();
            }
        }
        return withTime(plan, filters, plan.time());
    }

    /**
     * 跨片段分组不能在清理模型草案时丢掉业务条件。调用前已把原话绑定和指标固定值从草案分离。
     * 跨表去重的集合还须有明确的指标身份或经核实的度量范围，不能从明细表的存在猜总体。
     */
    static boolean needsGroupScope(Basis basis, Plan draft, List<Condition> verified, String question) {
        if (basis.composed()
                && (draft.filters() == null
                        || draft.filters().stream()
                                .anyMatch(
                                        filter -> filter == null || !QueryCorpus.isDateField(basis, filter.field())))) {
            // 既不能采纳未获授权的值，也不能删掉后放行范围更大的答案。
            return true;
        }
        // 即使新发布已把关联放在单个片段中，跨表去重仍不能丢失用户限定。
        return crossTableCount(draft)
                && !mentionsText(question, draft.metric())
                && verified.stream().noneMatch(condition -> condition
                        .field()
                        .table()
                        .equals(draft.fields().get(0).table()));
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
     * 新问题只保留能溯源到原话或同版确认映射的模型筛选。
     * 用户显式条件和指标固定筛选随后分别由各自的现有入口合并。
     */
    Plan groundIndependentFilters(Basis basis, Plan plan, String question, LocalDate today) {
        return groundIndependentFilters(basis, plan, question, today, null);
    }

    /**
     * 同一分组原词不能被规划再次用作同列的筛选。用户条件与固定规则仍在候选核验中分别绑定。
     */
    Plan groundIndependentFilters(Basis basis, Plan plan, String question, LocalDate today, QueryGoal goal) {
        return groundWithMonth(basis, plan, question, QueryDates.requestedMonth(question, today), goal);
    }

    /**
     * 文本月份与业务日期采用同一份时间证据，不能再从模型改写中解析。
     */
    Plan groundWithMonth(Basis basis, Plan plan, String question, YearMonth month, QueryGoal goal) {
        if (plan.filters() == null || plan.fields() == null) {
            // 无效形状仍交由原编译校验拒绝。
            return plan;
        }
        // 整体说明可能举出某个编码。它不能单独证明要用这个编码过滤，各项真实条件仍由范围绑定补回。
        var whole = goal == null ? null : goal.whole();
        var filterSource =
                whole != null && QueryRequestedScope.structuralValue(List.of(basis), plan, goal, question, whole)
                        ? question.replace(whole, " ")
                        : question;
        var filters = new ArrayList<>(plan.filters().stream()
                // 分组名称不应变成同一列的等值条件。固定条件与用户明确选择的值仍独立核验。
                .filter(filter -> filter == null
                        || filter.excluded()
                        || plan.grouping() == null
                        || !Objects.equals(plan.grouping().field(), filter.field())
                        || !QueryRequestedScope.structuralValue(List.of(basis), plan, goal, question, filter.value())
                                && !QueryRequestedScope.describesGroup(List.of(basis), plan, question, filter.value()))
                .filter(filter -> filter == null
                        || filter.field() == null
                        || filter.value() == null
                        || QueryCorpus.isDateField(basis, filter.field())
                        || requestedFilter(basis, filter, filterSource)
                        || mentionsMappedValue(basis, filter, filterSource))
                .toList());
        var monthFilter = confirmedMonthFilter(basis, plan, month);
        var time = plan.time();
        if (monthFilter != null) {
            // 明细月份已绑定确认编码，未被原话指定的日期草案不能附加另一个时间范围。
            var field = monthFilter.field();
            filters.removeIf(filter -> filter != null && field.equals(filter.field()));
            filters.add(monthFilter);
            if (time != null
                    && (field.equals(time.field())
                            || time.field() != null && !mentionsField(basis, question, time.field()))) {
                time = null;
            }
        }
        return withTime(plan, filters, time);
    }

    /**
     * 只在本次明细投影的对象里绑定唯一确认的 YYYY-MM 文本月份维度。
     */
    Condition confirmedMonthFilter(Basis basis, Plan plan, YearMonth month) {
        if (month == null || !"VALUES".equals(plan.operation())) {
            // 日期聚合依照指标的业务日期规则执行。
            return null;
        }
        var tables = plan.fields().stream()
                .filter(Objects::nonNull)
                .map(Field::table)
                .distinct()
                .toList();
        var months = basis.labels().keySet().stream()
                .filter(field -> tables.contains(field.table()) && isConfirmedMonth(basis, field))
                .toList();
        return months.size() == 1 ? new Condition(months.get(0), month.toString()) : null;
    }

    /**
     * 月份维度必须明确声明文本编码，不能把任意相似字符串列当成日期范围。
     */
    private boolean isConfirmedMonth(Basis basis, Field field) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        if (column == null || !column.nativeType().matches("(?i)(?:var)?char(?:\\(\\d+\\))?")) {
            return false;
        }
        var fact = basis.fact("COLUMN", column.columnId());
        return fact != null
                && fact.getContent().path("businessName").asText().contains("月份")
                && fact.getContent().path("meaning").asText().contains("YYYY-MM");
    }

    /**
     * 溯源检查使用能完整证明的确认值。无可证口径时保留原有编译和商品核验。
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
            var formula = MetricFormula.parse(fact.getContent().path("rule").asText());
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
     * 明示沿用日期或其他原条件时使用历史业务日，明确给出新日期则交给正常规划。
     */
    boolean keepsBusinessDay(String question) {
        return !requestsDate(question) && (REFERENCED_DATE.matcher(question).find() || keepsOtherConditions(question));
    }

    /**
     * 即使本轮修改日期，也需在服务端核对要求保留的原执行范围。
     */
    boolean keepsOtherConditions(String question) {
        return UNCHANGED_CONDITIONS.matcher(question).find();
    }

    /**
     * 区分补充新日期与仅明确要移动的历史日期列。
     */
    boolean requestsDate(String question) {
        return hasDateSelection(question) || CURRENT_DAY.matcher(question).find();
    }

    /**
     * 具体日号与问数入口使用同一规则，避免模型把对象编号转成日期筛选。
     */
    private static boolean hasDateSelection(String question) {
        return REQUESTED_DATE.matcher(question).find() || QueryDates.mentionsSpecificDate(question);
    }

    /**
     * 以实际历史条件为底稿，仅替换明确指定的日期和其他筛选。
     */
    Plan historicalConditions(Basis basis, Plan plan, Plan previous, String question, TimeSelection change) {
        return historicalConditions(basis, plan, previous, question, change, null);
    }

    /**
     * 只按确认的回指范围核验旧筛选，实际变更必须命中原物理列。
     */
    Plan historicalConditions(
            Basis basis, Plan plan, Plan previous, String question, TimeSelection change, Boolean retain) {
        if (plan.operation() == null
                || plan.filters() == null
                || !Objects.equals(plan.binding(), previous.binding())
                || !Objects.equals(plan.metric(), previous.metric())
                || plan.filters().stream()
                        .anyMatch(filter -> filter == null || filter.field() == null || filter.value() == null)) {
            // 历史条件只能并入同一已核验口径的有效计划。
            return null;
        }
        boolean keepOthers = change != null || (retain != null ? retain : keepsOtherConditions(question));
        var changes = plan.filters().stream()
                .filter(filter -> !QueryCorpus.isDateField(basis, filter.field()))
                .filter(filter -> !keepOthers || requestedFilter(basis, filter, question))
                .toList();
        var replaced = changes.stream().map(Condition::field).collect(Collectors.toSet());
        var priorTime = previous.time();
        var priorTimeField = priorTime == null ? null : priorTime.field();
        var changedDateField = change == null ? null : change.field();
        var filters = previous.filters().stream()
                .filter(filter -> !filter.field().equals(priorTimeField)
                        && !filter.field().equals(changedDateField))
                .filter(filter -> !replaced.contains(filter.field()))
                .filter(filter -> keepOthers || QueryCorpus.isDateField(basis, filter.field()))
                .collect(Collectors.toCollection(ArrayList::new));
        filters.addAll(changes);
        var time = change == null ? priorTime : change;
        if (priorTime != null && change != null && !priorTime.field().equals(change.field())) {
            // 单日可以作为另一日期维度的等值筛选同时保留。
            if ("DAY".equals(priorTime.mode())) {
                // 保留上一轮的单日，新日期承担本轮的时间维度。
                filters.add(new Condition(priorTime.field(), priorTime.start()));
            } else if ("DAY".equals(change.mode())) {
                // 保留原区间，本轮修改的另一日期以等值筛选表达。
                filters.add(new Condition(change.field(), change.start()));
                time = priorTime;
            } else {
                // 当前受控计划只支持一个日期区间。
                return null;
            }
        }
        if (time == null) {
            // 旧计划的单条日期筛选继续以正常的业务日表示。
            var dates = filters.stream()
                    .filter(filter -> QueryCorpus.isDateField(basis, filter.field()))
                    .toList();
            if (dates.size() == 1) {
                // 提取唯一业务日并去掉同列的重复筛选。
                var exact = dates.get(0);
                time = new TimeSelection(exact.field(), "DAY", exact.value(), exact.value(), false);
                filters.remove(exact);
            } else if (dates.isEmpty() && !keepOthers) {
                // 用户明确要求沿用日期时，缺少历史日期需要确认。
                return null;
            }
        }
        var base = change == null ? plan : previous;
        if (time != null && "TREND".equals(time.mode()) && !ARITY.containsKey(base.operation())) {
            // 逐日趋势口径只能继续用于支持聚合的运算。
            return null;
        }
        return withTime(base, filters, time);
    }

    /**
     * 日期追问沿用原发布、公式及输出字段，只从本轮计划读取待核实的筛选和时间。
     */
    Plan withHistoricalMetric(Plan proposal, Plan previous) {
        return withTime(previous, proposal.filters(), proposal.time());
    }

    /**
     * 只为唯一明确的日期列取得本轮的新时间条件。
     */
    TimeSelection changedHistoricalDate(
            Basis basis,
            Plan previous,
            Plan proposed,
            String question,
            Integer clarifiedOffset,
            LocalDate requestedDay) {
        var named = basis.labels().keySet().stream()
                .filter(field -> QueryCorpus.isDateField(basis, field) && mentionsField(basis, question, field))
                .toList();
        var historical = previous.filters().stream()
                .map(Condition::field)
                .filter(field -> QueryCorpus.isDateField(basis, field))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (previous.time() != null) {
            // 显式时间也属于已确认的日期候选。
            historical.add(previous.time().field());
        }
        var field = named.size() == 1
                ? named.get(0)
                : named.isEmpty() && historical.size() == 1
                        ? historical.iterator().next()
                        : null;
        if (field == null) {
            // 多日期列无法由模型建议直接消歧。
            return null;
        }
        if (requestedDay != null) {
            // 日期列由原口径和用户指代共同确定，日期值直接取自用户输入。
            String day = requestedDay.toString();
            return new TimeSelection(field, timeMode(proposed.time()), day, day, false);
        }
        if (clarifiedOffset != null) {
            // 用户只补充日期列时仍以历史实际值计算相邻日。
            var prior = previous.time();
            var exact = prior != null && prior.field().equals(field) ? prior : singleDateFilter(previous, field);
            if (exact == null || !"DAY".equals(exact.mode()) || !exact.start().equals(exact.end())) {
                // 只有单日可以作为相邻日基准。
                return null;
            }
            String day = parseDay(exact.start()).plusDays(clarifiedOffset).toString();
            return new TimeSelection(field, "DAY", day, day, false);
        }
        var time = proposed.time();
        return time != null && time.field().equals(field) && !Boolean.TRUE.equals(time.defaulted())
                ? time
                : singleDateFilter(proposed, field);
    }

    /**
     * 保留已提议的逐日聚合形式，普通单日查询使用等值条件。
     */
    private String timeMode(TimeSelection proposed) {
        return proposed != null && "TREND".equals(proposed.mode()) ? "TREND" : "DAY";
    }

    /**
     * 将已指定日期列上的单条等值条件转换为业务日。
     */
    private TimeSelection singleDateFilter(Plan plan, Field field) {
        var filters = plan.filters().stream()
                .filter(filter -> field.equals(filter.field()))
                .toList();
        if (filters.size() != 1) {
            // 多值或没有值都需要补充日期。
            return null;
        }
        String day = parseDay(filters.get(0).value()).toString();
        return new TimeSelection(field, "DAY", day, day, false);
    }

    /**
     * 原值必须来源于原话或本字段已确认的取值映射。
     */
    private boolean requestedFilter(Basis basis, Condition filter, String question) {
        String value = filter.value();
        boolean namesField = mentionsField(basis, question, filter.field());
        return mentionsText(question, value)
                && (namesField || value.length() > 1 && !requestsDate(value) && !QueryAliases.numericLiteral(value));
    }

    /**
     * 可用目录名、发布标题和含义定位用户明确指出的筛选列。
     */
    private boolean mentionsField(Basis basis, String question, Field field) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
        return mentionsText(question, field.column())
                || mentionsText(question, basis.labels().get(field))
                || fact != null
                        && (mentionsText(question, fact.getLabel())
                                || QueryAliases.names(fact.getContent())
                                        .anyMatch(alias -> mentionsText(question, alias)));
    }

    /**
     * 对英文标识和代码按完整词记账，允许它们直接贴中文叙述。
     */
    static boolean mentionsText(String question, String value) {
        return value != null
                && !value.isBlank()
                && Pattern.compile("(?i)(?<![A-Za-z0-9_$-])" + Pattern.quote(value) + "(?![A-Za-z0-9_$-])")
                        .matcher(question)
                        .find();
    }

    /**
     * 复用本人当前主题最近一次确认的单个业务日期。期间不明确时不猜测基准日。
     */
    Plan followBusinessDay(Basis basis, Plan plan, Plan previous, int offset) {
        if (plan.filters() == null
                || previous == null
                || !Objects.equals(plan.binding(), previous.binding())
                || !Objects.equals(plan.metric(), previous.metric())
                || offset == 0
                        && plan.time() != null
                        && "TREND".equals(plan.time().mode())) {
            // 不向不同口径或不同知识绑定借用日期。
            return null;
        }
        var time = previous.time();
        if (time == null) {
            var historical = previous.filters();
            if (historical == null
                    || historical.stream()
                            .anyMatch(filter ->
                                    filter == null || QueryCorpus.confirmedColumn(basis, filter.field()) == null)) {
                // 片段看不到全部历史筛选时，不能据此断定哪一列是唯一日期。
                return null;
            }
            // 兼容以普通等值条件保存的历史计划，只有确定为单个日期时才可沿用。
            var dateFilters = historical.stream()
                    .filter(filter -> QueryCorpus.isDateField(basis, filter.field()))
                    .toList();
            if (dateFilters.size() != 1) {
                return null;
            }
            var date = dateFilters.get(0);
            time = new TimeSelection(date.field(), "DAY", date.value(), date.value(), false);
        }
        if (!"DAY".equals(time.mode())
                || time.start() == null
                || !time.start().equals(time.end())
                || !QueryCorpus.isDateField(basis, time.field())) {
            // 多日结果没有唯一的前一天。
            return null;
        }
        var field = time.field();
        var date = parseDay(time.start()).plusDays(offset).toString();
        var filters = plan.filters().stream()
                .filter(filter -> !field.equals(filter.field()))
                .toList();
        return withTime(plan, filters, new TimeSelection(field, "DAY", date, date, false));
    }

    /**
     * 只移动已验证日指标的时间范围，按日保留原计算和筛选，避免快照跨日相加。
     */
    Plan followPreviousWeek(Basis basis, Plan previous, LocalDate anchor) {
        return bindWeek(basis, previous, QueryDates.previousMonday(anchor));
    }

    /**
     * 自然周已在日历服务核验，只检查授权列和聚合条件。
     */
    Plan bindWeek(Basis basis, Plan previous, LocalDate monday) {
        var time = previous.time();
        if (time == null
                || time.field() == null
                || previous.filters() == null
                || previous.operation() == null
                || !ARITY.containsKey(previous.operation())
                || !QueryCorpus.isDateField(basis, time.field())) {
            // 尚未验证逐日统计口径时不能按历史结果推导新范围。
            return null;
        }
        var date = time.field();
        var filters = previous.filters().stream()
                .filter(filter -> !date.equals(filter.field()))
                .toList();
        return withTime(
                previous,
                filters,
                new TimeSelection(
                        date, "TREND", monday.toString(), monday.plusDays(6).toString(), false));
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
                plan.grouping());
    }

    /**
     * 核对每个非时间参数是否来自本轮输入、固定指标口径或沿用的执行证据。
     */
    QueryUsage.ParameterUse checkFilterEvidence(
            Basis basis, Plan plan, String question, QueryProtocol.Memory memory, List<Condition> requested) {
        return checkFilterEvidence(basis, plan, question, memory, requested, null);
    }

    /**
     * 将本轮独立得出的文本月份作为可追溯的等值参数共同核对。
     */
    QueryUsage.ParameterUse checkFilterEvidence(
            Basis basis,
            Plan plan,
            String question,
            QueryProtocol.Memory memory,
            List<Condition> requested,
            YearMonth month) {
        return checkWithHistory(basis, plan, question, memory, requested, month, null);
    }

    /**
     * 只有显式承接时可检查历史参数，仍须逐项证明字段和值的归属。
     */
    QueryUsage.ParameterUse checkWithHistory(
            Basis basis,
            Plan plan,
            String question,
            QueryProtocol.Memory memory,
            List<Condition> requested,
            YearMonth month,
            QueryHistory reference) {
        boolean published = false;
        var context = new LinkedHashSet<String>();
        boolean follows = reference != null
                ? reference.continuation()
                : CONDITION_CONTINUATION.matcher(question).find()
                        || keepsOtherConditions(question)
                        || QueryDates.previousWeekFollowup(question)
                        || QueryRequestedScope.shortFollowupValue(question) != null
                        || memory.recent().stream()
                                .anyMatch(turn -> turn.plan() != null
                                        && QueryDates.followupMonth(
                                                        question, turn.plan().time())
                                                != null);
        var fixed = provenFixedFilters(basis, plan);
        var monthFilter = confirmedMonthFilter(basis, plan, month);

        for (var filter : plan.filters()) {
            if (QueryCorpus.isDateField(basis, filter.field())
                    || requested.contains(filter)
                    || filter.equals(monthFilter)) {
                // 业务日期和已绑定原话条件分别由时间及范围流程核对。
                continue;
            }
            if (fixed.contains(filter) || mentionsMappedValue(basis, filter, question)) {
                // 只将确切采用的发布依据计入参数使用记录。
                published = true;
                continue;
            }
            if (requestedFilter(basis, filter, question)) {
                // 可作为参数的字面值必须出现在用户原话中。
                continue;
            }
            if (follows) {
                // 同一发布上已核验的原参数可以在明确沿用时保留。
                var inherited = Stream.concat(memory.recent().stream(), memory.earlier().stream())
                        // 新回指只认本轮选定的历史来源，不把同值的更早轮次误写成提供者。
                        .filter(turn -> reference == null || turn.requestId().equals(reference.previousId()))
                        .filter(turn -> turn.plan() != null
                                && Objects.equals(turn.plan().binding(), plan.binding())
                                && turn.plan().filters() != null
                                && turn.plan().filters().contains(filter))
                        .findFirst();
                if (inherited.isPresent()) {
                    // 记录实际为这个参数提供证据的轮次。
                    context.add(inherited.orElseThrow().requestId());
                    continue;
                }
            }
            // 未经确认的模型编码不能成为实际数据库参数。
            throw QueryFailure.knowledge();
        }
        return new QueryUsage.ParameterUse(List.copyOf(context), published);
    }

    /**
     * 明确日期优先，未给日期时只使用原请求时间锚点。
     */
    private TimeSelection resolvePeriod(Basis basis, Plan plan, TimeSelection selected, LocalDate today) {
        if (selected.field() == null
                || !QueryCorpus.isDateField(basis, selected.field())
                || !("DAY".equals(selected.mode())
                        || "TREND".equals(selected.mode())
                        || "RANGE".equals(selected.mode()))) {
            throw QueryFailure.knowledge();
        }
        boolean trend = "TREND".equals(selected.mode());
        boolean range = "RANGE".equals(selected.mode());
        if ((trend || range) && !ARITY.containsKey(plan.operation())) {
            throw QueryFailure.knowledge();
        }
        LocalDate start = selected.start() == null ? null : parseDay(selected.start());
        LocalDate end = selected.end() == null ? null : parseDay(selected.end());
        boolean defaulted = start == null && end == null;
        var exact = plan.filters().stream()
                .filter(filter -> selected.field().equals(filter.field()))
                .toList();
        if (!exact.isEmpty()) {
            // 同一日期上的等值与区间只能表达同一个已明确业务日。
            var day = parseDay(exact.get(0).value());
            if (exact.size() != 1 || start != null && !start.equals(day) || end != null && !end.equals(day)) {
                throw QueryFailure.knowledge();
            }
            start = end = day;
            defaulted = false;
        }
        if (trend) {
            end = end == null ? today : end;
            start = start == null ? end.minusDays(6) : start;
        } else if (range) {
            // 合计窗口必须提供两个确定边界，不继承趋势默认近七日。
            if (start == null || end == null) {
                throw QueryFailure.knowledge();
            }
        } else {
            start = start != null ? start : end != null ? end : today;
            end = end == null ? start : end;
            if (!start.equals(end)) {
                throw QueryFailure.knowledge();
            }
        }
        if (end.isBefore(start) || java.time.temporal.ChronoUnit.DAYS.between(start, end) > 365) {
            throw QueryFailure.resource();
        }
        return new TimeSelection(selected.field(), selected.mode(), start.toString(), end.toString(), defaulted);
    }

    /**
     * 日期解析失败不能变成数据库的隐式日期转换。
     */
    private LocalDate parseDay(String text) {
        try {
            return LocalDate.parse(text);
        } catch (java.time.DateTimeException invalid) {
            throw QueryFailure.invalidParameter();
        }
    }

    /**
     * 编译有限读操作，并按已确认指标及所有实际依赖检查口径。
     */
    Compiled compile(Basis basis, Plan proposal, boolean mysql, String database) {
        var plan = applyMetricFilters(basis, proposal);
        if (plan.operation() == null
                || plan.fields() == null
                || plan.filters() == null
                || plan.fields().isEmpty()
                || plan.fields().size() > 4
                || plan.filters().size() > 8) {
            throw QueryFailure.knowledge();
        }
        var arity = ARITY.get(plan.operation());
        if (arity == null && !"VALUES".equals(plan.operation())
                || arity != null && arity != plan.fields().size()) {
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
        // AND 条件顺序不改变业务含义，固定顺序也使等价执行指纹一致。
        var filters = plan.filters().stream()
                .filter(item -> plan.time() == null || !plan.time().field().equals(item.field()))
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
        Object subset = null;
        if (arity != null) {
            // 核验真实表达式与确认指标，不让模型擅改字段、单位或必需连接。
            var metric = metric(basis, plan);
            usage.fact(metric);
            for (var fact : metric.getDependencies()) {
                if ("COLUMN".equals(fact.getKind())) {
                    // 库存覆盖计数即使只投影商品键也必须关联快照存在性。
                    var field = basis.fields().get(fact.getTargetId());
                    if (field == null) {
                        throw QueryFailure.knowledge();
                    }
                    required.add(field.table());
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
                        MetricFormula.parse(metric.getContent().path("rule").asText());
                subset = bindFilter(basis, new Condition(field, formula.subsetValue()))
                        .value();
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
                projection.add(unitField);
                usage.field(unitField, "UNIT_CHECK");
            } else if ("FIXED".equals(rules.getUnitMode())) {
                // 模型可以省略单位，但不能把不同分母的提议改贴成已确认单位。
                unit = "COUNT_SHARE".equals(plan.operation()) && "成".equals(plan.unit()) ? "成" : rules.getUnit();
                QueryMetricOutput.requireUnit(plan.unit(), unit);
            }
            // 实际分组或额外筛选可能改变指标默认描述的统计范围，不能把默认范围拼进本轮说明。
            var fixed = fixedFilters(basis, rules);
            boolean narrowed = filters.stream()
                    .anyMatch(filter -> !QueryCorpus.isDateField(basis, filter.field()) && !fixed.contains(filter));
            if (narrowed || plan.grouping() != null) {
                // 不回显可能受限的筛选值，分组与截取数量从实际编译结果补入。
                meaning = metric.getLabel() + (narrowed ? "已按指定条件筛选。" : "按各组分别统计。");
            } else {
                // 没有额外业务范围的查询保留指标解释及使用边界。
                meaning = metric.getContent().path("meaning").asText()
                        + metric.getContent().path("usage").asText();
            }
            columns.add(new QueryColumnVO("value", metric.getLabel()));
        } else {
            // 明细保留实际列标识，展示名取同版确认的字段治理。
            plan.fields().forEach(field -> columns.add(detailColumn(basis, field)));
        }

        var time = plan.time();
        boolean trend = time != null && "TREND".equals(time.mode());
        var comparison = QueryMonthComparison.from(time);
        var grouping = plan.grouping();
        if (grouping != null) {
            // 使用同一发布的已确认列，并继续执行正常的关联基数与输出权限检查。
            if (arity == null
                    || trend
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
        if (comparison != null
                && (arity == null
                        || time.field() == null
                        || filters.stream().anyMatch(filter -> time.field().equals(filter.field())))) {
            // 只比较同一确认指标完整的两个自然月，不接受额外限制该业务日期的条件。
            throw QueryFailure.knowledge();
        }
        if (time != null) {
            if (!QueryCorpus.isDateField(basis, time.field())) {
                throw QueryFailure.knowledge();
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
        String select = arity == null ? String.join(", ", selected) : aggregate(plan.operation(), selected, unit);
        String dimension = grouping == null ? null : sqlField(grouping.field(), aliases, mysql);
        String measure = select;
        String date = time == null ? null : sqlField(time.field(), aliases, mysql);
        var parameters = new ArrayList<Object>();
        if (trend) {
            columns.add(0, new QueryColumnVO("date", "业务日期"));
            select = date + ", " + select;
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
        if (subset != null) {
            // 月份投影的参数在分子之前，公共筛选的参数在分子之后。
            parameters.add(subset);
        }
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
        var sql = new StringBuilder("SELECT ").append(select).append(" FROM ");
        // 每个去重对象的均值以分母为起点，缺少明细的对象仍计入同一业务范围。
        boolean perKey = "SUM_PER_DISTINCT".equals(plan.operation());
        var first = perKey ? plan.fields().get(1).table() : required.iterator().next();
        sql.append(sqlTable(basis, first, mysql, database)).append(' ').append(aliases.get(first));
        var path = new QueryJoinPath().select(basis, required, first, plan, filters);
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
                values.forEach(
                        member -> parameters.add(bindFilter(basis, member).value()));
                continue;
            }
            // 采用真实列类型，避免依赖数据库隐式类型转换。
            usage.field(field, "FILTER");
            predicates.add(sqlField(field, aliases, mysql) + (filter.excluded() ? " <> ?" : " = ?"));
            var argument = bindFilter(basis, filter).value();
            parameters.add(argument);
            // 业务取值可能本身受限，只有执行逻辑使用形如 sku.code = ? 的实际值。
            if (argument instanceof LocalDate day) {
                scope.add(day.toString());
            }
        }
        if (!predicates.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", predicates));
        }
        if (trend) {
            sql.append(" GROUP BY ").append(date).append(" ORDER BY ").append(date);
        } else if (comparison != null) {
            sql.append(" GROUP BY 1 ORDER BY 1");
        } else if (grouping != null) {
            // 固定空指标排后，以维度作为并列结果的稳定顺序。
            sql.append(" GROUP BY ").append(dimension).append(" ORDER BY ");
            scope.add("按" + columns.get(0).getLabel() + "分组");
            if (grouping.order() != null) {
                // 排序取指标投影，维度值只用于消除并列顺序的不确定性。
                if (subset != null) {
                    // 排序中的空值判断再次使用同一条件表达式。
                    parameters.add(subset);
                }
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
                trend ? new QuerySeriesWindowVO(time.start(), time.end()) : null,
                usage.finish(aliases.keySet()),
                joinKeys);
    }

    /**
     * 聚合必须匹配发布中已确认的指标公式。
     */
    GovernanceFactVO metric(Basis basis, Plan plan) {
        Integer arity = ARITY.get(plan.operation());
        if (arity == null || plan.fields() == null || plan.fields().size() != arity) {
            throw QueryFailure.knowledge();
        }
        var metrics = basis.facts().values().stream()
                .filter(f -> "METRIC".equals(f.getTarget().getKind()))
                .toList();
        var named =
                metrics.stream().filter(f -> f.getLabel().equals(plan.metric())).toList();
        // 没有确切同名项时，只兼容原有的求和表述和未提供名称的旧计划。
        var matches = (named.isEmpty() ? metrics : named)
                .stream()
                        .filter(f -> QueryMetricOutput.matchesName(plan, f.getLabel()))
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
        var formula = MetricFormula.parse(fact.getContent().path("rule").asText());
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
        var table = basis.tables().get(field.table());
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
     * 明细表头与可读说明共用已确认的短业务名称。
     */
    private QueryColumnVO detailColumn(Basis basis, Field field) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
        if (fact == null) {
            // 缺少治理名称时保留目录中的实际列名。
            return new QueryColumnVO(field.column(), field.column());
        }
        String name = fact.getContent().path("businessName").asText("").strip();
        if (name.isBlank()) {
            // 发布索引中的字段标签仍来自同版确认依据。
            name = Objects.toString(fact.getLabel(), "").strip();
        }
        return new QueryColumnVO(field.column(), name.isBlank() ? field.column() : name);
    }

    /**
     * 运算结构只来自服务端允许的语法。
     */
    private String aggregate(String operation, List<String> fields, String unit) {
        var first = fields.get(0);
        return switch (operation) {
            case "COUNT_DISTINCT" -> "COUNT(DISTINCT " + first + ")";
            case "SUM" -> "SUM(" + first + ")";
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
                var scale = "成".equals(unit) ? "10.0" : "100.0";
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
        } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
            // 参数不能被数据库自动截断或解释成另一种业务条件。
            throw QueryFailure.invalidParameter();
        }
        throw QueryFailure.knowledge();
    }
}
