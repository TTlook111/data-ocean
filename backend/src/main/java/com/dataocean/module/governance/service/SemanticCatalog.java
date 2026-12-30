package com.dataocean.module.governance.service;

import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import tools.jackson.databind.JsonNode;

/**
 * 从一次同源授权读取派生的语义目录。复用确认修订，不创建可独立编辑的定义副本。
 *
 * @param version 仅标记传输协议，不代替治理及正式发布修订
 * @param concepts 精确身份与可定位的业务语义
 */
public record SemanticCatalog(int version, List<Concept> concepts) {
    /**
     * 目录项的不可变业务身份及依赖。日期、单位和筛选仍从同一事实的执行规则取得。
     *
     * @param kind 治理类别
     * @param objectId 锚点目录对象
     * @param id 稳定目标
     * @param revision 确认修订
     * @param label 受控名称
     * @param businessName 已确认业务名称
     * @param aliases 当前字段的业务术语，不发送原始样本
     * @param grain 表或指标的统计粒度
     * @param preferred 已明确适用边界的默认口径，不能替代授权
     * @param dependencies 所需目标的同源键
     * @param missing 本次集合内未取得的必要引用
     * @param mappings 仅含已发布的字段编码与含义
     * @param dimensions 明确允许的维度，空数组表示不允许分组
     * @param cardinality 已确认的数量关系及键说明
     * @param usageFacts 同一确认修订的业务解释，不作为 SQL 指令或授权
     * @param expression 完整解析的计算树，缺项时不生成
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Concept(
            String kind,
            String objectId,
            String id,
            String revision,
            String label,
            String businessName,
            String aliases,
            String grain,
            boolean preferred,
            List<String> dependencies,
            List<String> missing,
            JsonNode mappings,
            @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode dimensions,
            String cardinality,
            List<UsageFact> usageFacts,
            Expression expression) {}

    /**
     * 核对表字段的使用口径时保留原内容路径和完整值，不拼接或重写业务决定。
     *
     * @param path 当前确认修订的内容项
     * @param value 获准发送的原值
     */
    public record UsageFact(String path, String value) {}

    /**
     * 仅允许随授权章节交给规划与复核的已确认项目，不包含采样、敏感原件或审核人。
     */
    private static final List<String> USAGE_PATHS = List.of(
            "fieldRole",
            "rowIdentity",
            "dataScope",
            "unitRequirement",
            "unit",
            "nullMeaning",
            "emptyMeaning",
            "zeroMeaning",
            "timeSemantics",
            "timeZoneMode",
            "businessTimeZone",
            "usageRule",
            "usageNotes",
            "qualityNotes");

    /**
     * 只使用受控业务算子，列以当前目录的稳定编号表示。
     *
     * @param operator 计算、列引用或常量运算
     * @param value 列编号或已确认的子集值
     * @param arguments 依序排列的操作数，除法左侧为分子
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Expression(String operator, String value, List<Expression> arguments) {
        /**
         * 叶节点的空参数列表可以省略。
         */
        public Expression {
            arguments = arguments == null ? List.of() : arguments;
        }
    }

    /**
     * 输入已由调用者限定到同源、同次核验。相同目标的不同修订不能合并。
     */
    public static SemanticCatalog from(Collection<GovernanceFactVO> facts) {
        Map<String, GovernanceFactVO> index = facts.stream()
                .collect(Collectors.toMap(fact -> key(fact.getTarget()), Function.identity(), (left, right) -> {
                    // 同一目标可能由多个章节引用，必须是相同的固定事实。
                    if (!left.equals(right)) {
                        throw new IllegalArgumentException("同一治理目标存在冲突的确认修订");
                    }
                    return left;
                }));
        var concepts = index.values().stream()
                .sorted(Comparator.comparing(fact -> key(fact.getTarget())))
                .map(fact -> describe(fact, index))
                .toList();
        return new SemanticCatalog(1, concepts);
    }

    /**
     * 复用发布目标类型与身份，避免不同类型的同号目标冲突。
     */
    private static String key(GovernanceTargetVO target) {
        return target.getKind() + ":" + target.getObjectId() + ":" + target.getTargetId();
    }

    /**
     * 只投影受控业务信息，缺失引用不会隐式扩大当前可见范围。
     */
    private static Concept describe(GovernanceFactVO fact, Map<String, GovernanceFactVO> index) {
        var target = fact.getTarget();
        var content = fact.getContent();
        var dependencies = fact.getDependencies().stream()
                .map(SemanticCatalog::key)
                .distinct()
                .sorted()
                .toList();
        var missing = dependencies.stream().filter(id -> !index.containsKey(id)).toList();
        var metric = "METRIC".equals(target.getKind());
        var grain = metric ? content.path("metricRules").path("grain") : content.path("rowGrain");
        Expression expression = null;
        if (metric && missing.isEmpty()) {
            // 只使用当前确认指标直接声明的列，禁止同名外部列替补。
            var formula = MetricFormula.parse(content.path("rule").asString(""));
            var columns = dependencies.stream()
                    .map(index::get)
                    .filter(dep -> "COLUMN".equals(dep.getTarget().getKind()))
                    .toList();
            if (formula != null) {
                var ids = formula.bind(columns, GovernanceFactVO::getLabel, column -> column.getTarget()
                        .getTargetId());
                if (!ids.isEmpty()) {
                    expression = tree(formula, ids);
                }
            }
        }
        return new Concept(
                target.getKind(),
                target.getObjectId(),
                target.getTargetId(),
                fact.getRevisionId(),
                fact.getLabel(),
                content.path("businessName").asString(""),
                content.path("queryAliases").asString(""),
                grain.asString(""),
                metric && content.path("defaultMetric").asBoolean(false),
                dependencies,
                missing,
                content.get("valueMappings"),
                content.path("metricRules").get("dimensionFieldIds"),
                "RELATION".equals(target.getKind()) ? content.path("rule").asString("") : "",
                USAGE_PATHS.stream()
                        .filter(path -> content.path(path).isString())
                        .map(path -> new UsageFact(path, content.get(path).asString()))
                        .toList(),
                expression);
    }

    /**
     * 编译器和语义模型共用同一个受限公式解析结果，分子条件不能移至总体。
     */
    static Expression tree(MetricFormula formula, List<String> ids) {
        if (formula.expression() != null) {
            return formula.bound(ids);
        }
        var first = new Expression("COLUMN", ids.get(0), List.of());
        if (ids.size() == 1) {
            return op(formula.operation(), first);
        }
        var second = new Expression("COLUMN", ids.get(1), List.of());
        return switch (formula.operation()) {
            case "SUM_PRODUCT" -> op("SUM", op("MULTIPLY", first, second));
            case "SUM_DIFFERENCE" -> op("SUM", op("SUBTRACT", first, second));
            case "SUM_PER_DISTINCT" -> op("DIVIDE", op("SUM", first), op("COUNT_DISTINCT", second));
            case "SUM_RATIO" -> op("DIVIDE", op("SUM", first), op("SUM", second));
            case "COUNT_SHARE" -> op(
                    "DIVIDE",
                    op(
                            "COUNT_DISTINCT",
                            op(
                                    "WHEN_EQUAL",
                                    second,
                                    new Expression("LITERAL", formula.subsetValue(), List.of()),
                                    first)),
                    op("COUNT_DISTINCT", first));
            default -> throw new IllegalArgumentException("未知指标运算");
        };
    }

    /**
     * 不可变的内部运算节点。
     */
    private static Expression op(String operator, Expression... arguments) {
        return new Expression(operator, null, List.of(arguments));
    }
}
