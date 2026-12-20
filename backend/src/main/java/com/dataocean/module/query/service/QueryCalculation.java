package com.dataocean.module.query.service;

import com.dataocean.module.query.service.QueryProtocol.Plan;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 对照当前可执行的计划类型，拦截把明确的复合计算降级成单个原始数量的提议。
 * 只识别运算关系，不从行业名词或字段名猜测公式。
 */
public enum QueryCalculation {
    /**
     * 成数与百分数采用不同的展示尺度。
     */
    TENTHS("占[^。！？?；;]{0,80}?(?:几成|多少成)", "缺少匹配的条件占比口径，无法换算成数。1 成等于 10%。"),

    /**
     * 子集的限制不能被当作整个统计范围的过滤条件。
     */
    PERCENT("占[^。！？?；;]{0,80}?(?:百分之几|百分之多少|多少[%％]|多少比例|多大比例)|占比(?:是|为)?多少", "缺少匹配的条件占比口径，无法计算百分比。"),

    /**
     * 显式除法不能只交付一个操作数。
     */
    DIVISION("(?<![排剔去移])除以(?!外|[上下][^，,。；;！？?]{0,30}外)|÷|相除|比值(?:是|为)?多少", "缺少与分子和分母匹配的汇总比值口径。"),

    /**
     * 平均每个对象与按权重计算都需要独立确认汇总粒度。
     */
    AVERAGE("平均每|加权(?:平均|均值|均价)|按([^，,。；;！？?]{1,30})加权|每[^，,。；;！？?]{1,18}平均", "缺少符合指定分母或权重的平均值口径。"),

    /**
     * 行级乘积累加与对其中一个输入列求和不可互换。
     */
    PRODUCT("乘以|相乘|用[^，,。；;！？?]{1,30}乘(?!坐|车|客|员)[^，,。；;！？?]+", "缺少匹配的逐行乘积汇总口径。"),

    /**
     * 并列问题保留两个量，不能只交付一项。
     */
    PARALLEL("(?:和|与|及)[^，,。；;！？?]{1,40}分别(?:是|为)?多少", "当前计划只能返回一个指标，请分别提问。");

    /**
     * 只检查用户原文中的运算短语。
     */
    private final Pattern expression;

    /**
     * 回看仅返回固定说明，不暴露输入、字段或模型输出。
     */
    private final String detail;

    /**
     * 预编译运算短语，避免随候选数重复解析。
     */
    QueryCalculation(String expression, String detail) {
        this.expression = Pattern.compile(expression);
        this.detail = detail;
    }

    /**
     * 沿用原有权限拒绝和澄清。按组、按月或多列明细并列展示仍由原执行器核验。
     */
    static Plan check(String question, Plan plan, boolean comparingMonths) {
        // 仅无结构化运算目标的旧回执沿用原检查，恢复时不重新调用模型。
        return verify(
                Arrays.stream(values())
                        .filter(value -> value.expression.matcher(question).find())
                        .toList(),
                plan,
                comparingMonths);
    }

    /**
     * 新协议只验证 Python 的明确业务约束与实际计划一致，不二次理解用户原话。
     */
    static Plan verify(List<QueryCalculation> required, Plan plan, boolean comparingMonths) {
        for (var calculation : required) {
            // 只放行与原文一致的运算类别，具体字段、顺序和条件交由已发布公式核对。
            if (!calculation.matches(plan, comparingMonths)) {
                throw QueryFailure.unsupported(calculation);
            }
        }
        if ("COUNT_SHARE".equals(plan.operation())) {
            // 缺省沿用治理百分比，只有用户明确要求成数才能换算，拒绝其他单位提议。
            var unit = required.contains(TENTHS) ? "成" : "%";
            if (!"%".equals(plan.unit())) {
                QueryMetricOutput.requireUnit(plan.unit(), unit);
            }
            if (!unit.equals(plan.unit())) {
                return new Plan(
                        plan.decision(),
                        plan.clarification(),
                        plan.binding(),
                        plan.operation(),
                        plan.metric(),
                        unit,
                        plan.fields(),
                        plan.filters(),
                        plan.time(),
                        plan.grouping());
            }
        }
        return plan;
    }

    /**
     * 权重必须来自唯一的加权短语，不接受模型从其他分句挪来的字段名或任意截短的词尾。
     */
    static boolean namesWeight(String question, String weight) {
        var phrases = AVERAGE.expression
                .matcher(question)
                .results()
                .map(match -> match.group(1))
                .filter(Objects::nonNull)
                .toList();
        return phrases.size() == 1
                && (phrases.get(0).equals(weight) || phrases.get(0).endsWith("的" + weight));
    }

    /**
     * 区分用户要求的运算与多个可独立交付的分组或明细。
     */
    private boolean matches(Plan plan, boolean comparingMonths) {
        var operation = plan.operation();
        return switch (this) {
            case PRODUCT -> "SUM_PRODUCT".equals(operation);
            case DIVISION, AVERAGE -> "SUM_PER_DISTINCT".equals(operation) || "SUM_RATIO".equals(operation);
            case TENTHS, PERCENT -> "COUNT_SHARE".equals(operation);
            case PARALLEL -> comparingMonths
                    || plan.grouping() != null
                    || "VALUES".equals(operation)
                            && plan.fields() != null
                            && plan.fields().size() > 1;
        };
    }

    /**
     * 诊断码和正式反馈共用固定枚举，不保存原始算式。
     */
    String diagnostic() {
        return "UNSUPPORTED_" + name();
    }

    /**
     * 旧的知识缺口按原提示展示，未知诊断不能直接返回。
     */
    static String detail(String code) {
        for (var calculation : values()) {
            if (calculation.diagnostic().equals(code)) {
                return calculation.detail;
            }
        }
        return null;
    }
}
