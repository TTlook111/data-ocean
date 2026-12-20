package com.dataocean.module.query.service;

/**
 * 结构化运算代码与历史诊断文案。业务决策由 Python 返回。
 */
public enum QueryCalculation {
    /**
     * 成数与百分数采用不同的展示尺度。
     */
    TENTHS("缺少匹配的条件占比口径，无法换算成数。1 成等于 10%。"),

    /**
     * 子集的限制不能被当作整个统计范围的过滤条件。
     */
    PERCENT("缺少匹配的条件占比口径，无法计算百分比。"),

    /**
     * 显式除法不能只交付一个操作数。
     */
    DIVISION("缺少与分子和分母匹配的汇总比值口径。"),

    /**
     * 平均每个对象与按权重计算都需要独立确认汇总粒度。
     */
    AVERAGE("缺少符合指定分母或权重的平均值口径。"),

    /**
     * 行级乘积累加与对其中一个输入列求和不可互换。
     */
    PRODUCT("缺少匹配的逐行乘积汇总口径。"),

    /**
     * 并列问题保留两个量，不能只交付一项。
     */
    PARALLEL("当前计划只能返回一个指标，请分别提问。");

    /**
     * 回看仅返回固定说明，不暴露输入、字段或模型输出。
     */
    private final String detail;

    /**
     * 只保存对用户可见的固定文案。
     */
    QueryCalculation(String detail) {
        this.detail = detail;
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
