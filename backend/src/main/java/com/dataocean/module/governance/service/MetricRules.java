package com.dataocean.module.governance.service;

import com.dataocean.module.governance.entity.dto.MetricFilterDTO;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 指标确认和问数共用的可执行结构约束，由各自调用者提供权威字段类型。
 */
public final class MetricRules {

    /**
     * 币种和文本等值筛选可使用的原生列类型。
     */
    private static final Pattern TEXT = Pattern.compile("(?i)(char|varchar|character|text|enum).*");

    /**
     * 固定等值条件可使用的原生数值类型。
     */
    private static final Pattern NUMBER =
            Pattern.compile("(?i)(tinyint|smallint|mediumint|int|integer|bigint|decimal|numeric|double|float|real).*");

    /**
     * 指标单位沿用结果显示可交付的有限字符范围。
     */
    private static final Pattern UNIT = Pattern.compile("[\\p{L}\\p{N} ./_%²³-]{1,32}");

    /**
     * 仅提供共享的口径校验。
     */
    private MetricRules() {}

    /**
     * 草稿可以不完整，确认和执行必须明确三类规则且全部引用可核验列。
     */
    public static boolean complete(MetricRulesDTO rules, Function<String, String> type) {
        if (rules == null
                || rules.getDateMode() == null
                || rules.getFixedFilters() == null
                || rules.getUnitMode() == null
                || rules.getFixedFilters().size() > 8) {
            // 未填写不能当作已确认无约束。
            return false;
        }
        boolean date =
                switch (rules.getDateMode()) {
                    case "NONE" -> absent(rules.getDateFieldId());
                    case "BUSINESS_DAY" -> !absent(rules.getDateFieldId())
                            && "date".equalsIgnoreCase(type.apply(rules.getDateFieldId()));
                    default -> false;
                };
        boolean unit =
                switch (rules.getUnitMode()) {
                    case "NONE" -> absent(rules.getUnit()) && absent(rules.getUnitFieldId());
                    case "FIXED" -> validUnit(rules.getUnit()) && absent(rules.getUnitFieldId());
                    case "COLUMN" -> absent(rules.getUnit())
                            && !absent(rules.getUnitFieldId())
                            && TEXT.matcher(Objects.toString(type.apply(rules.getUnitFieldId()), ""))
                                    .matches();
                    default -> false;
                };
        var filters = rules.getFixedFilters();
        var required = rules.getRequiredFilterFieldIds();
        var dimensions = rules.getDimensionFieldIds();
        return date
                && (rules.getGrain() == null
                        || !rules.getGrain().isBlank() && rules.getGrain().length() <= 240)
                && (dimensions == null
                        || dimensions.size() <= 30
                                && dimensions.stream().distinct().count() == dimensions.size()
                                && dimensions.stream().allMatch(id -> !absent(id) && type.apply(id) != null))
                && unit
                && filters.stream().allMatch(filter -> validFilter(filter, type))
                && filters.stream().map(MetricFilterDTO::getFieldId).distinct().count() == filters.size()
                && (required == null
                        || required.size() <= 8
                                && required.stream()
                                        .allMatch(id -> !absent(id)
                                                && !id.equals(rules.getDateFieldId())
                                                && filters.stream().noneMatch(filter -> id.equals(filter.getFieldId()))
                                                && filterType(type.apply(id)))
                                && required.stream().distinct().count() == required.size());
    }

    /**
     * 对已通过完整性检查的口径按公式位置核验列。去重键不要求数值类型，复合量必须确认输出单位。
     */
    public static boolean validOperands(
            MetricFormula formula, MetricRulesDTO rules, List<String> ids, Function<String, String> type) {
        if (ids.size() != formula.fields().size() || formula.composite() && !"FIXED".equals(rules.getUnitMode())) {
            return false;
        }
        return switch (formula.operation()) {
                // 树的列必须能够在同一批准范围内唯一绑定，实际类型在编译对应操作数时检查。
            case "EXPRESSION" -> formula.expression() != null && ids.stream().allMatch(id -> type.apply(id) != null);
            case "COUNT_DISTINCT" -> true;
            case "SUM_PER_DISTINCT" -> numeric(type.apply(ids.get(0)));
            case "COUNT_SHARE" -> {
                // 子集条件不得再限制分母。公共日期和其他维度的筛选仍适用于两侧。
                var field = ids.get(1);
                var required = rules.getRequiredFilterFieldIds();
                yield "%".equals(rules.getUnit())
                        && !field.equals(ids.get(0))
                        && validFilter(new MetricFilterDTO(field, formula.subsetValue()), type)
                        && rules.getFixedFilters().stream().noneMatch(filter -> field.equals(filter.getFieldId()))
                        && (required == null || !required.contains(field));
            }
            case "SUM", "SUM_DIFFERENCE", "SUM_PRODUCT", "SUM_RATIO" -> ids.stream()
                    .allMatch(id -> numeric(type.apply(id)));
            default -> false;
        };
    }

    /**
     * AI 候选中的执行规则字段随原公式引用一起固定治理依赖。
     */
    public static Set<String> fieldIds(MetricRulesDTO rules) {
        var fields = new LinkedHashSet<String>();
        if (rules != null) {
            // 允许草稿暂未填写日期、币种或固定条件。
            fields.add(rules.getDateFieldId());
            fields.add(rules.getUnitFieldId());
            if (rules.getDimensionFieldIds() != null) {
                // 显式维度和公式输入一样需要经过同版核实。
                fields.addAll(rules.getDimensionFieldIds());
            }
            if (rules.getRequiredFilterFieldIds() != null) {
                // 需要本轮明确取值的维度也须固定治理修订。
                fields.addAll(rules.getRequiredFilterFieldIds());
            }
            if (rules.getFixedFilters() != null) {
                rules.getFixedFilters().stream()
                        .filter(Objects::nonNull)
                        .map(MetricFilterDTO::getFieldId)
                        .forEach(fields::add);
            }
        }
        fields.removeIf(MetricRules::absent);
        return fields;
    }

    /**
     * 固定条件只接受有类型的数值或文本，业务日期由专属规则控制。
     */
    private static boolean validFilter(MetricFilterDTO filter, Function<String, String> type) {
        if (filter == null
                || absent(filter.getFieldId())
                || absent(filter.getValue())
                || filter.getValue().length() > 120) {
            return false;
        }
        var nativeType = Objects.toString(type.apply(filter.getFieldId()), "");
        if (TEXT.matcher(nativeType).matches()) {
            return true;
        }
        if (!numeric(nativeType)) {
            return false;
        }
        try {
            // 与查询阶段的数值绑定约束一致，不能把不可绑定的值写成确认规则。
            var value = new BigDecimal(filter.getValue()).stripTrailingZeros();
            return value.precision() <= 65 && Math.abs((long) value.scale()) <= 65;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    /**
     * 必要筛选与已确认的固定筛选使用相同的文本及数值类型。
     */
    private static boolean filterType(String type) {
        return type != null && (TEXT.matcher(type).matches() || numeric(type));
    }

    /**
     * 汇总及数值等值绑定使用实际目录的数值类型。
     */
    public static boolean numeric(String type) {
        return type != null && NUMBER.matcher(type).matches();
    }

    /**
     * 治理固定值和来源读取的单位必须满足相同的交付格式，空白属于缺失。
     */
    public static boolean validUnit(String unit) {
        return !absent(unit) && UNIT.matcher(unit).matches();
    }

    /**
     * 草稿缺省和空输入统一表示未填写。
     */
    private static boolean absent(String value) {
        return value == null || value.isBlank();
    }
}
