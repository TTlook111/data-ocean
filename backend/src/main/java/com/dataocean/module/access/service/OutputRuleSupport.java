package com.dataocean.module.access.service;

import java.text.Normalizer;
import java.util.List;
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
     * 在交付、回看及导出时核对客户电话号码。
     */
    public static final String CUSTOMER_PHONE = "不得返回客户联系电话";

    /**
     * 按已验证的完整正文精确识别，配置核对可列出同一组可执行限制。
     */
    private static final List<String> EXECUTABLE = List.of(PROCUREMENT, CUSTOMER_PHONE);

    /**
     * 保持现有执行器对空白、中文句号和全半角点号的处理。
     */
    private static final Pattern IGNORED_MARKS = Pattern.compile("[\\s。．.]");

    /**
     * 规则按采集目录中的稳定字段身份执行，可供任何业务来源配置。
     */
    private static final Pattern COLUMN_OUTPUT = Pattern.compile("不得返回字段\\s*[:：]\\s*([1-9][0-9]{0,18})[。.]?");

    /**
     * 实际字段名及治理语义中的采购限制。
     */
    private static final Pattern PURCHASE_VALUE = Pattern.compile("采购.{0,8}(成本|单价|价格|进价|金额)|进货.{0,8}(成本|单价|价格|金额)|进价|"
            + "(purchase|procurement|supplier|unit|product)[_ .-]*(cost|price)|(^|[^a-z])cost([^a-z]|$)");

    /**
     * 识别稳定字段、治理标签和 JSON 键中的电话号码语义。
     */
    private static final Pattern PHONE_FIELD = Pattern.compile(
            "联系(?:电话|手机|号码)|客户(?:的)?(?:电话|手机号|手机号码|座机)|(?:电话|手机|座机)号(?:码)?|座机"
                    + "|(?<![a-z])(?:phone|mobile|telephone|tel)(?![a-z])",
            Pattern.CASE_INSENSITIVE);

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
                && (EXECUTABLE.contains(IGNORED_MARKS.matcher(content).replaceAll(""))
                        || protectedColumn(content) != null);
    }

    /**
     * 返回通用字段规则的确切稳定编号，其余规则沿用各自的核验方式。
     */
    public static String protectedColumn(String content) {
        if (content == null) {
            // 缺失正文不代表已确认的可执行限制。
            return null;
        }
        var match = COLUMN_OUTPUT.matcher(content.strip());
        if (!match.matches()) {
            // 非结构化限制保持原有处理。
            return null;
        }
        try {
            // 列编号必须能够指向采集目录的稳定身份类型。
            return Long.toString(Long.parseLong(match.group(1)));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * 识别适用的单条规则，禁止用一种限制代替另一种限制。
     */
    public static boolean matches(String content, String canonical) {
        return content != null
                && canonical.equals(IGNORED_MARKS.matcher(content).replaceAll(""));
    }

    /**
     * 配置预览展示执行器支持的完整规则正文。
     */
    public static List<String> supportedContents() {
        return List.of(PROCUREMENT, CUSTOMER_PHONE, "不得返回字段：字段编号");
    }

    /**
     * 识别描述中与受限采购金额相关的内容。
     */
    public static boolean procurementValue(String description) {
        return PURCHASE_VALUE.matcher(description.toLowerCase(Locale.ROOT)).find();
    }

    /**
     * 技术字段使用的驼峰、下划线和全角文字与治理标签共同参与核对。
     */
    public static boolean customerPhoneField(String description) {
        if (description == null) {
            // 缺少这一项说明时继续核查其他已确认元数据。
            return false;
        }
        var normalized = Normalizer.normalize(description, Normalizer.Form.NFKC).strip();
        if ("电话".equals(normalized)) {
            // 实际字段只标为电话时仍属于号码投影。
            return true;
        }
        return PHONE_FIELD
                .matcher(normalized.replaceAll("([a-z0-9])([A-Z])", "$1 $2"))
                .find();
    }
}
