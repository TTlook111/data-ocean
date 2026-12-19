package com.dataocean.module.query.service;

import com.dataocean.module.query.service.QueryProtocol.Plan;

import java.util.regex.Pattern;

/**
 * 对照当前可执行的计划类型，拦截把明确的复合计算降级成单个原始数量的提议。
 * 只识别运算关系，不从行业名词或字段名猜测公式。
 */
enum QueryCalculation {
    /**
     * 成数与百分数采用不同的展示尺度。
     */
    TENTHS("占[^。！？?；;]{0,80}?(?:几成|多少成)", "当前不支持按分子和分母计算占比并换算成数。1 成等于 10%。"),

    /**
     * 子集的限制不能被当作整个统计范围的过滤条件。
     */
    PERCENT("占[^。！？?；;]{0,80}?(?:百分之几|百分之多少|多少[%％]|多少比例|多大比例)|占比(?:是|为)?多少", "当前不支持分别统计子集和总体后计算百分比。"),

    /**
     * 显式除法不能只交付一个操作数。
     */
    DIVISION("(?<![排剔去移])除以(?!外|[上下][^，,。；;！？?]{0,30}外)|÷|相除|比值(?:是|为)?多少", "当前不支持将分子和分母分别汇总后相除。"),

    /**
     * 平均每个对象与按权重计算都需要独立确认汇总粒度。
     */
    AVERAGE("平均每|加权(?:平均|均值|均价)|按[^，,。；;！？?]{1,30}加权|每[^，,。；;！？?]{1,18}平均", "当前不支持按指定分母或权重计算平均值。"),

    /**
     * 行级乘积累加与对其中一个输入列求和不可互换。
     */
    PRODUCT("乘以|相乘|用[^，,。；;！？?]{1,30}乘(?!坐|车|客|员)[^，,。；;！？?]+", "当前不支持逐行计算乘积后汇总。"),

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
    static void check(String question, Plan plan, boolean comparingMonths) {
        for (var calculation : values()) {
            if (!calculation.expression.matcher(question).find()) {
                continue;
            }
            if (calculation == PARALLEL
                    && (comparingMonths
                            || plan.grouping() != null
                            || "VALUES".equals(plan.operation())
                                    && plan.fields() != null
                                    && plan.fields().size() > 1)) {
                // 单个指标的分组或多个受控明细字段可以独立交付，不把并列误当除法。
                return;
            }
            throw QueryFailure.unsupported(calculation);
        }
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
