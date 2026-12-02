package com.dataocean.module.access.service;

import java.util.regex.Pattern;

/**
 * 配置核对和问数执行共用的规则正文识别。规则名称不参与判定。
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
}
