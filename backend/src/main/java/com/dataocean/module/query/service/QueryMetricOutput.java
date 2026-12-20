package com.dataocean.module.query.service;

import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.QueryGoal;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 限定指标输出名称和单位。来源中的指标含义与换算方式始终由其确认修订提供。
 */
final class QueryMetricOutput {

    /**
     * 只提取有明确分组动作的维度名，点名对象、日期及物理列仍由各自的证据核验。
     */
    private static final Pattern GROUP = Pattern.compile(
            "(?:按(?:[^，,。；;！？?]{1,32}所在)?|各|每个|每家|[一二两三四五六七八九十0-9]+种)" + "([\\p{L}\\d_]{1,32}?)(?:分组|汇总|分别|统计|的|已|未)");

    /**
     * 全量限定必须和合计要求出现在同一分句。
     */
    private static final Pattern TOTAL = Pattern.compile("(?:所有|全部)[^，,。；;！？?]{1,60}(?:合计|汇总|总额|总计)");

    /**
     * 只识别数量问法后的文字，不跨越原问与补充之间的换行。
     */
    private static final Pattern QUANTITY = Pattern.compile("(?:多少|几)\\h*(?=\\S)");

    /**
     * 复合单位的分子、英文缩写的前缀不能单独作为计量单位。
     */
    private static final Pattern UNIT_CONTINUATION = Pattern.compile("[a-zA-Z0-9_./／²³%每]");

    /**
     * 保留每个疑问量词后的原文位置，未出现数量问法时不必解析候选的计量规则。
     */
    static List<Integer> quantityOffsets(String question) {
        return QUANTITY.matcher(question).results().map(match -> match.end()).toList();
    }

    /**
     * 只用已确认的固定单位作字面核对，不推断行业单位或改变模型的实际输出。
     */
    static boolean asksForUnit(String question, List<Integer> offsets, String unit) {
        return offsets.stream()
                .anyMatch(start -> question.startsWith(unit, start)
                        && !UNIT_CONTINUATION
                                .matcher(question)
                                .region(start + unit.length(), question.length())
                                .lookingAt());
    }

    /**
     * 规划限额与交付复核共用原文显式点名的完整指标，不从召回正文推断名称。
     */
    static List<String> explicitNames(String question, List<Basis> candidates) {
        var names = candidates.stream()
                .flatMap(basis -> basis.facts().values().stream())
                .filter(fact -> "METRIC".equals(fact.getTarget().getKind()))
                .map(fact -> fact.getLabel())
                .distinct()
                .filter(name -> QuerySql.mentionsText(question, name))
                .toList();
        // 嵌套名称只保留完整项，例如“净能耗”不能只匹配“能耗”。
        return names.stream()
                .filter(name ->
                        names.stream().noneMatch(other -> other.length() > name.length() && other.contains(name)))
                .toList();
    }

    /**
     * 原话只点名一个完整指标而模型截短名称时，丢弃短名称对应的计算列。
     * 后续仍由同一发布的唯一修订恢复输入，保留原有的单位、时间、筛选和分组校验。
     */
    static Plan restoreFullName(String question, Plan plan, List<Basis> candidates) {
        if (!"READY".equals(plan.decision())
                || plan.metric() == null
                || plan.metric().isBlank()
                || "VALUES".equals(plan.operation())) {
            return plan;
        }
        var names = explicitNames(question, candidates);
        if (names.size() != 1
                || matchesName(plan, names.get(0))
                || !names.get(0).contains(plan.metric())) {
            // 并列指标、其他含义和已匹配的输入不参与名称恢复。
            return plan;
        }
        return new Plan(
                plan.decision(),
                plan.clarification(),
                plan.binding(),
                plan.operation(),
                names.get(0),
                plan.unit(),
                List.of(),
                plan.filters(),
                plan.time(),
                plan.grouping());
    }

    /**
     * 对照同源已核权的候选。明确的指标或维度冲突时不改写成另一个口径，交回用户确认。
     */
    static boolean agreesWithQuestion(String question, QueryCandidate chosen, List<Basis> candidates, QueryGoal goal) {
        var plan = chosen.plan();
        // 当前目标已经独立理解，旧原话中被修订的指标不能重新覆盖最新答复。
        var structured = goal != null && goal.answer() != null;
        var explicit = explicitNames(structured ? Objects.toString(goal.measure(), "") : question, candidates);
        if (explicit.size() == 1
                && chosen.compiled().columns().stream()
                        .noneMatch(column -> "value".equals(column.getName())
                                && explicit.get(0).equals(column.getLabel()))) {
            // 以实际编译的结果列为准，不用模型自报的名称代替最终采用的指标。
            return false;
        }
        if (goal != null
                && goal.axis() != null
                && (plan.time() == null || !"TREND".equals(plan.time().mode()) || plan.grouping() != null)) {
            // 时间轴必须落实在实际业务日期上，不能退化成区间合计或指标排名。
            return false;
        }
        if (!structured && plan.grouping() != null && QuerySql.requestsDailyBreakdown(question)) {
            // 当前时间轴不能同时承载额外的业务分组，逐日要求不能被替换成按某个对象汇总。
            return false;
        }
        if (goal != null && goal.ranked()) {
            // 按最终采用的片段再次核对实编译列。只比较已确定目标，不再从句式提取分组。
            return QueryRanking.matches(plan, goal, List.of(chosen.basis()))
                    && (!knownDimension(candidates, goal.dimension()) || matchesGroup(chosen, goal.dimension()));
        }
        // 优先读取意图节点定位的维度。没有可核实的目标时，旧回执仍可按原文复核。
        var dimension = goal == null ? null : goal.dimension();
        boolean grouped = dimension != null && question.contains(dimension) && knownDimension(candidates, dimension);
        if (grouped && !matchesGroup(chosen, dimension)) {
            // 已识别维度约束实际分组，原话中其他明确的分组要求仍须逐一核对。
            return false;
        }
        if (structured) {
            // 分组必须由明确的分组目标支持。历史筛选编辑保持原分组。
            return Boolean.TRUE.equals(goal.filterOnly())
                    || (dimension == null ? plan.grouping() == null : plan.grouping() != null);
        }
        var groups = GROUP.matcher(question);
        while (groups.find()) {
            // 仅将已确认的业务名称和别名作为约束。单纯出现在筛选里的名称不要求分组。
            var name = groups.group(1);
            if (knownDimension(candidates, name)) {
                // 每项要求都要匹配，不能只接受第一项后忽略另一项。
                if (!matchesGroup(chosen, name)) {
                    return false;
                }
                grouped = true;
            }
        }
        var total = TOTAL.matcher(question);
        if (!grouped && plan.grouping() != null && total.find()) {
            // 全量合计没有逐组输出要求，不能凭候选示例增加分组。
            return false;
        }
        return true;
    }

    /**
     * 只使用同源可见片段里已确认的列名和别名。
     */
    private static boolean knownDimension(List<Basis> candidates, String name) {
        return !QueryRequestedScope.dimensions(candidates, name).isEmpty();
    }

    /**
     * 以真正编译的维度为准，不能用其他片段中的同名字段替代。
     */
    private static boolean matchesGroup(QueryCandidate chosen, String name) {
        var grouping = chosen.plan().grouping();
        return grouping != null && QueryRequestedScope.matchesDimension(chosen.basis(), grouping.field(), name);
    }

    /**
     * 只读取明确的结果单位指令，不从公式里的字段名称或输入单位推测结果。
     */
    private static final Pattern OUTPUT_UNIT =
            Pattern.compile("(?:^|[，,。；;\\s])(?:(?:结果|输出|展示|计量)?单位(?:为|是|[:：])?\\s*([\\p{L}\\d%²³/／._-]{1,32})"
                    + "|按\\s*([\\p{L}\\d%²³._-]+[/／每][\\p{L}\\d²³._-]+?)\\s*(?:报出|报|显示|展示|计量))"
                    + "(?=[，,。；;！？!?]|$)");

    /**
     * 模型给出的非空名称必须能回到当前指标，不允许仅凭同一物理列替换统计对象。
     */
    static boolean matchesName(Plan plan, String label) {
        String name = plan.metric();
        return name == null
                || name.isBlank()
                || label.equals(name)
                || "SUM".equals(plan.operation()) && (label + "总量").equals(name);
    }

    /**
     * 已编译的固定单位始终完整交付。仅允许经原话和输入列双重确认的加权均值省写分母。
     */
    static void checkFixedUnit(String question, QueryCandidate chosen, QueryGoal goal) {
        checkQuestion(question, chosen.compiled().unit(), weightedNumerator(question, chosen, goal));
    }

    /**
     * 汇总比值已经过公式和有序字段校验。权重必须唯一指向同一片段的分母列。
     */
    private static String weightedNumerator(String question, QueryCandidate chosen, QueryGoal goal) {
        var plan = chosen.plan();
        if (goal == null || goal.weight() == null) {
            // 普通比值没有独立指定的加权依据。
            return null;
        }
        if (!"SUM_RATIO".equals(plan.operation()) || !question.contains(goal.weight())) {
            // 不允许用其他运算或检索改写替代明确的加权要求。
            throw QueryFailure.knowledge();
        }
        var basis = chosen.basis();
        // 原文和意图均已确认该权重短语。保留完整字段词，允许带有原话的前置修饰。
        var name = goal.weight().substring(goal.weight().lastIndexOf('的') + 1);
        if (name.length() < 2) {
            // 不以单个字推定分母。
            return null;
        }
        var weights = basis.facts().values().stream()
                .filter(fact -> "COLUMN".equals(fact.getTarget().getKind()))
                .filter(fact -> fact.getContent()
                        .path("businessName")
                        .asText("")
                        .strip()
                        .endsWith(name))
                .map(fact -> basis.fields().get(fact.getTarget().getTargetId()))
                .toList();
        var denominator = plan.fields().get(1);
        boolean explicit = QueryCalculation.namesWeight(question, goal.weight());
        if ((explicit || !weights.isEmpty()) && !weights.equals(List.of(denominator))) {
            // 显式加权必须有唯一列。已确认的权重冲突时，即使单位完全相同也拒绝。
            throw QueryFailure.knowledge();
        }
        if (!explicit
                || goal.measure() == null
                || !goal.measure().equals(plan.metric())
                || !question.contains(goal.measure())) {
            // 未明确点名完整指标和加权关系时仍要求完整复合单位。
            return null;
        }
        var top = columnUnit(basis, plan.fields().get(0));
        var bottom = columnUnit(basis, denominator);
        return !top.isEmpty()
                        && !bottom.isEmpty()
                        && (top + "/" + bottom)
                                .equals(normalize(chosen.compiled().unit()))
                ? top
                : null;
    }

    /**
     * 输入单位来自实际参与公式的已确认列，不能由指标名称或用户指定的单位反推。
     */
    private static String columnUnit(Basis basis, Field field) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
        return fact == null ? "" : normalize(fact.getContent().path("unit").asText(""));
    }

    /**
     * 动态单位只能按实测值完整匹配。
     */
    static void checkQuestion(String question, String actual) {
        checkQuestion(question, actual, null);
    }

    /**
     * 按原话核实每条交付要求。多个不一致的结果单位不能由出现顺序决定。
     */
    private static void checkQuestion(String question, String actual, String shorthand) {
        var matcher = OUTPUT_UNIT.matcher(question);
        while (matcher.find()) {
            // 保留分母方向，单位不明或不兼容时不交付替代量。
            var requested = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
            if (!normalize(requested).equals(shorthand)) {
                requireUnit(requested, actual);
            }
        }
    }

    /**
     * 动态单位在读取参与行后才可确定。空结果没有可核验的计量值，不凭模型补写单位。
     */
    static void checkMeasured(String proposed, String question, String supplement, String actual) {
        if (actual == null || actual.isBlank()) {
            return;
        }
        requireUnit(proposed, actual);
        checkQuestion(question, actual);
        if (supplement != null) {
            // 交付前同时检查原问和用户补充的明确要求。
            checkQuestion(supplement, actual);
        }
    }

    /**
     * 只统一每单位的书写形式，不做数量级换算或不区分大小写的单位匹配。
     */
    static void requireUnit(String proposed, String actual) {
        if (proposed != null && !proposed.isBlank() && !normalize(proposed).equals(normalize(actual))) {
            // 不相容的单位不能只改展示文字后继续执行。
            throw QueryFailure.knowledge();
        }
    }

    /**
     * 已确认的原始单位仍用于显示与审计。
     */
    private static String normalize(String unit) {
        return unit == null ? "" : unit.strip().replace('／', '/').replace('每', '/');
    }

    /**
     * 无状态的输出核验无需实例。
     */
    private QueryMetricOutput() {}
}
