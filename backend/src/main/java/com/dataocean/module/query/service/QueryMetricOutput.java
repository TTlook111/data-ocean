package com.dataocean.module.query.service;

import com.dataocean.module.query.service.QueryProtocol.Plan;

import java.util.regex.Pattern;

/**
 * 限定指标输出名称和单位。来源中的指标含义与换算方式始终由其确认修订提供。
 */
final class QueryMetricOutput {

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
     * 按原话核实交付要求。多个明确且不一致的结果单位不能由出现顺序决定。
     */
    static void checkQuestion(String question, String actual) {
        var matcher = OUTPUT_UNIT.matcher(question);
        while (matcher.find()) {
            // 保留分母方向，单位不明或不兼容时不交付替代量。
            requireUnit(matcher.group(1) == null ? matcher.group(2) : matcher.group(1), actual);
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
