package com.dataocean.module.access.service;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 配置核对、问数和治理读取共用的输出规则识别。规则名称不参与判定。
 */
public final class OutputRuleSupport {

    /**
     * 可以按已治理投影及结果内容确定性执行的采购限制。
     */
    public static final String PROCUREMENT = "不得返回商品采购成本或采购单价";

    /**
     * 保持现有执行器对空白、中文句号和全半角点号的处理。
     */
    private static final Pattern IGNORED_MARKS = Pattern.compile("[\\s。．.]");

    /**
     * 实际字段名及治理语义中的采购限制。
     */
    private static final Pattern PURCHASE_VALUE = Pattern.compile("采购.{0,8}(成本|单价|价格|进价|金额)|进货.{0,8}(成本|单价|价格|金额)|进价|"
            + "(purchase|procurement|supplier|unit|product)[_ .-]*(cost|price)|(^|[^a-z])cost([^a-z]|$)");

    /**
     * 本类只提供无状态的正文判定。
     */
    private OutputRuleSupport() {
        // 禁止实例化。
    }

    /**
     * 只接受当前能够执行的完整规则，未识别的正文保持阻断。
     */
    public static boolean queryExecutable(String content) {
        return content != null
                && PROCUREMENT.equals(IGNORED_MARKS.matcher(content).replaceAll(""));
    }

    /**
     * 识别描述中与受限采购金额相关的内容。
     */
    public static boolean procurementValue(String description) {
        return PURCHASE_VALUE.matcher(description.toLowerCase(Locale.ROOT)).find();
    }
}
