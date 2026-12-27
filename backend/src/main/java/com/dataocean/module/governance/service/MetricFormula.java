package com.dataocean.module.governance.service;

import com.dataocean.module.governance.service.SemanticCatalog.Expression;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 治理确认与只读编译共享的封闭公式。只提取逻辑字段和分子常量，不保留 SQL 片段。
 *
 * @param operation 受支持的聚合运算
 * @param fields 运算依次引用的物理字段，保留可选的模式限定
 * @param expression 已确认的结构化运算树，不接收自由 SQL
 * @param subsetValue 条件去重占比的分子取值，其他运算为空
 */
public record MetricFormula(String operation, List<String> fields, String subsetValue, Expression expression) {
    /**
     * 只读取治理修订中已落盘的闭合表达式，不接受模型携带公式。
     */
    private static final JsonMapper TREE = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    /**
     * 原有不可变审批记录沿用原来的结构。
     */
    public MetricFormula(String operation, List<String> fields, String subsetValue) {
        this(operation, fields, subsetValue, null);
    }

    /**
     * 只提取字段槽位，所有实际列仍由本版直接依赖解析。
     */
    private static MetricFormula structured(String rule) {
        if (rule.length() > 4000) {
            return null;
        }
        try {
            var tree = TREE.readValue(rule, Expression.class);
            var names = new LinkedHashSet<String>();
            if (!valid(tree, names, 0) || names.isEmpty() || names.size() > 4) {
                return null;
            }
            return new MetricFormula("EXPRESSION", List.copyOf(names), null, tree);
        } catch (JacksonException invalid) {
            return null;
        }
    }

    /**
     * 封闭操作码、节点元数、深度和常量类型。未识别的指令不进入 SQL。
     */
    private static boolean valid(Expression node, Set<String> names, int depth) {
        if (node == null || node.operator() == null || node.arguments() == null || depth > 12) {
            return false;
        }
        var args = node.arguments();
        var value = node.value();
        int arity =
                switch (node.operator()) {
                    case "COLUMN", "LITERAL", "NUMBER" -> 0;
                    case "SUM", "COUNT", "COUNT_DISTINCT", "ROUND" -> 1;
                    case "MULTIPLY", "SUBTRACT", "DIVIDE", "COALESCE", "DISTINCT_BY" -> 2;
                    case "WHEN_EQUAL", "WHEN_NOT_EQUAL" -> 3;
                    default -> -1;
                };
        if (arity != args.size() || (arity == 0) != (value != null)) {
            return false;
        }
        if (arity == 0) {
            if ("COLUMN".equals(node.operator())) {
                names.add(value);
                return value.matches(FIELD);
            }
            return "NUMBER".equals(node.operator())
                    ? value.matches("[0-9]{1,12}(?:\\.[0-9]{1,8})?")
                    : !value.isBlank() && value.length() <= 120;
        }
        return args.stream().allMatch(child -> valid(child, names, depth + 1));
    }

    /**
     * 将正式表列的槽位替换成当前发布的稳定编号，保留操作数顺序。
     */
    public Expression bound(List<String> ids) {
        return bindNode(expression, ids);
    }

    /**
     * 递归替换列引用，不更改常量。
     */
    private Expression bindNode(Expression node, List<String> ids) {
        return new Expression(
                node.operator(),
                "COLUMN".equals(node.operator()) ? ids.get(fields.indexOf(node.value())) : node.value(),
                node.arguments().stream().map(child -> bindNode(child, ids)).toList());
    }

    /**
     * 字段须带表名。允许用模式区分同名表。
     */
    private static final String FIELD = "[\\p{L}_][\\p{L}\\p{N}_]*(?:\\.[\\p{L}_][\\p{L}\\p{N}_]*){1,2}";

    /**
     * 只识别当前编译器支持的运算，要求匹配整段公式。
     */
    private static final Pattern SUM = Pattern.compile(
            "SUM\\s*\\(\\s*(" + FIELD + ")(?:\\s*([-*])\\s*(" + FIELD + "))?\\s*\\)", Pattern.CASE_INSENSITIVE);

    /**
     * 去重键只接受单个已确认字段。
     */
    private static final String DISTINCT = "COUNT\\s*\\(\\s*DISTINCT\\s+(" + FIELD + ")\\s*\\)";

    /**
     * 比值按聚合后的两项计算。分子、分母不接受进一步嵌套。
     */
    private static final Pattern RATIO = Pattern.compile(
            "SUM\\s*\\(\\s*(" + FIELD + ")\\s*\\)\\s*/\\s*(?:" + DISTINCT + "|SUM\\s*\\(\\s*(" + FIELD + ")\\s*\\))",
            Pattern.CASE_INSENSITIVE);

    /**
     * 子集只允许一个等值条件。条件值在执行时绑定参数，且分子、分母必须使用同一个键。
     */
    private static final Pattern SHARE = Pattern.compile(
            "COUNT\\s*\\(\\s*DISTINCT\\s+CASE\\s+WHEN\\s+(" + FIELD
                    + ")\\s*=\\s*'([\\p{L}\\p{N}_.+ -]{1,120})'\\s+THEN\\s+(" + FIELD
                    + ")\\s+END\\s*\\)\\s*/\\s*" + DISTINCT,
            Pattern.CASE_INSENSITIVE);

    /**
     * 普通去重计数不带子集。
     */
    private static final Pattern COUNT = Pattern.compile(DISTINCT, Pattern.CASE_INSENSITIVE);

    /**
     * 解析固定运算和字段。无法执行的正文留在草稿供人工修订。
     */
    public static MetricFormula parse(String text) {
        if (text == null) {
            // 尚未填写公式的草稿没有可校验的运算。
            return null;
        }
        var rule = text.strip();
        if (rule.startsWith("{")) {
            return structured(rule);
        }
        var sum = SUM.matcher(rule);
        if (sum.matches()) {
            // 乘积和差额均先按行计算，再求和。
            if (sum.group(2) == null) {
                return new MetricFormula("SUM", List.of(sum.group(1)), null);
            }
            var op = "*".equals(sum.group(2)) ? "SUM_PRODUCT" : "SUM_DIFFERENCE";
            return new MetricFormula(op, List.of(sum.group(1), sum.group(3)), null);
        }
        var count = COUNT.matcher(rule);
        if (count.matches()) {
            return new MetricFormula("COUNT_DISTINCT", List.of(count.group(1)), null);
        }
        var ratio = RATIO.matcher(rule);
        if (ratio.matches()) {
            // 第二项的聚合方式决定分母粒度，保留操作数方向。
            return ratio.group(2) == null
                    ? new MetricFormula("SUM_RATIO", List.of(ratio.group(1), ratio.group(3)), null)
                    : new MetricFormula("SUM_PER_DISTINCT", List.of(ratio.group(1), ratio.group(2)), null);
        }
        var share = SHARE.matcher(rule);
        if (share.matches()
                && share.group(3).equalsIgnoreCase(share.group(4))
                && !share.group(2).isBlank()) {
            // 计划中只传去重键、子集列，取值始终来自已确认公式。
            return new MetricFormula("COUNT_SHARE", List.of(share.group(3), share.group(1)), share.group(2));
        }
        return null;
    }

    /**
     * 复合运算额外核对两个输入的依赖与单位，不能沿用缺少这些信息的旧口径。
     */
    public boolean composite() {
        return switch (operation) {
            case "EXPRESSION", "SUM_PRODUCT", "SUM_RATIO", "SUM_PER_DISTINCT", "COUNT_SHARE" -> true;
            default -> false;
        };
    }

    /**
     * 在同一授权修订集合内把限定列名绑定到稳定身份，保持公式顺序。缺项和重名都不能猜测。
     */
    public <T> List<String> bind(List<T> columns, Function<T, String> label, Function<T, String> identity) {
        var keys = new ArrayList<String>();
        for (var field : fields) {
            // 不能通过候选顺序消解模式或表列身份冲突。
            var matches = columns.stream()
                    .filter(column -> references(field, label.apply(column)))
                    .toList();
            if (matches.size() != 1) {
                return List.of();
            }
            keys.add(identity.apply(matches.get(0)));
        }
        return List.copyOf(keys);
    }

    /**
     * 仅允许相同的表列身份。带模式的引用不可以匹配另一模式的同名表。
     */
    public static boolean references(String reference, String qualifiedField) {
        return reference.equalsIgnoreCase(qualifiedField)
                || reference.indexOf('.') == reference.lastIndexOf('.')
                        && qualifiedField
                                .substring(qualifiedField.indexOf('.') + 1)
                                .equalsIgnoreCase(reference);
    }
}
