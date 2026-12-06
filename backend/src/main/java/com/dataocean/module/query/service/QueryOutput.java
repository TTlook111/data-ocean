package com.dataocean.module.query.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.service.QueryProtocol.Field;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * 执行前独立核对真实投影及输出规则，旧规则检查不会用于新的交付。
 */
final class QueryOutput {

    /**
     * 明确表示采购价格的字段语义，供 JSON 键和文本标签共用。
     */
    private static final Pattern PROCUREMENT_LABEL = Pattern.compile(
            "(?:(?:商品)?(?:采购(?:成本|单价|价格|进价|金额)|进货(?:成本|单价|价格|金额)|进价)"
                    + "|\\b(?:purchase|procurement|supplier)[ _.-]*(?:unit[ _.-]*)?(?:cost|price)\\b)",
            Pattern.CASE_INSENSITIVE);

    /**
     * 完整读取金额的数字部分，避免把年份前几位或日期片段当成金额。
     */
    private static final Pattern AMOUNT = Pattern.compile(
            "(?:(?:人民币|美元|CNY|RMB|USD|[¥$€£])\\s*)?[+-]?\\s*"
                    + "(?:(?>(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?)(?!\\s*(?:[年月日]|[-/.]\\s*\\d))"
                    + "|[零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟点]+\\s*(?:元|圆|块|美元|角|分))",
            Pattern.CASE_INSENSITIVE);

    /**
     * 文本须把采购标签和金额关联起来，名称及说明文字保留原意。
     */
    private static final Pattern PROCUREMENT_AMOUNT = Pattern.compile(
            PROCUREMENT_LABEL.pattern() + "\\s*(?:\\([^()\\r\\n]{1,12}\\)\\s*)?(?:约为|为|是|is\\b)?\\s*[:=]?\\s*"
                    + AMOUNT.pattern(),
            Pattern.CASE_INSENSITIVE);

    /**
     * 只给明确的日期元数据字段放行匹配其语义的标量。
     */
    private static final Pattern YEAR_FIELD =
            Pattern.compile("(?i)(?:(?:business|effective|valid|fiscal)[ _-]*)?year|(?:业务|生效|会计)?(?:年份|年度|年)");

    /**
     * 业务日期可按标准 ISO 文本或八位整型保存。
     */
    private static final Pattern DATE_FIELD =
            Pattern.compile("(?i)(?:(?:business|effective|start|end)[ _-]*)?date|(?:业务|生效|开始|结束)?日期");

    /**
     * 电话分隔符按有限长度匹配，格式化后的号码与原串采用同一检查。
     */
    private static final String PHONE_SEPARATOR = "[\\p{Zs}\\t().\\p{Pd}]{0,3}";

    /**
     * 覆盖带国家码的号码、境内手机号及区号座机、常见北美分组号码。
     */
    private static final Pattern PHONE_NUMBER =
            Pattern.compile("(?<![0-9])(?:\\+" + PHONE_SEPARATOR + "[1-9](?:" + PHONE_SEPARATOR + "[0-9]){7,14}"
                    + "|1" + PHONE_SEPARATOR + "[3-9](?:" + PHONE_SEPARATOR + "[0-9]){9}"
                    + "|0[0-9]{2,3}(?:" + PHONE_SEPARATOR + "[0-9]){7,8}"
                    + "|(?:\\([2-9][0-9]{2}\\)\\h{0,2}|[2-9][0-9]{2}[-.\\h])[0-9]{3}[-.\\h][0-9]{4})"
                    + "(?![0-9])");

    /**
     * 明示电话语义时也检查没有区号的短号，避免把裸业务编号当作电话。
     */
    private static final Pattern LABELED_PHONE_NUMBER =
            Pattern.compile("(?i)(?:电话|手机号(?:码)?|手机号码|座机|phone(?:[ _-]?number)?|telephone|tel)"
                    + "\\h*(?:为|是|is\\b)?\\h*[:=]?\\h*[0-9](?:" + PHONE_SEPARATOR + "[0-9]){6,7}(?![0-9])");

    /**
     * 明确把受限字段用作条件时，仍需后续实际投影及结果核验。
     */
    private static final Pattern FILTER_ONLY =
            Pattern.compile("(?s).*(?:(?:作为|用于|按|以).{0,20}(?:条件|筛选|过滤)|不(?:返回|展示|显示)).*");

    /**
     * 明确要求返回的采购金额在读取发布正文之前就拒绝。
     */
    void checkDirectRequest(List<OutputRuleVO> rules, String question) {
        checkSupported(rules);
        boolean restricted = applies(rules, OutputRuleSupport.PROCUREMENT)
                        && OutputRuleSupport.procurementValue(question)
                || applies(rules, OutputRuleSupport.CUSTOMER_PHONE) && OutputRuleSupport.customerPhoneField(question);
        if (restricted && !FILTER_ONLY.matcher(question).matches()) {
            // 过滤类提问还需通过独立语义检查和实际投影核对。
            throw QueryFailure.denied();
        }
    }

    /**
     * 在问数的安全边界只处理明确可核验的规则，规则未知时关闭交付。
     */
    void checkSupported(List<OutputRuleVO> rules) {
        if (!supported(rules)) {
            // 对当前无法核查的规则关闭结果交付。
            throw QueryFailure.denied();
        }
    }

    /**
     * 比对返回列血缘，过滤条件的字段独立处理。
     */
    void checkProjection(List<OutputRuleVO> rules, QueryCorpus.Basis basis, List<Field> fields) {
        checkSupported(rules);
        var protectedColumns = rules.stream()
                .map(rule -> OutputRuleSupport.protectedColumn(rule.getContent()))
                .filter(Objects::nonNull)
                .toList();
        if (!protectedColumns.isEmpty()) {
            for (var field : fields) {
                // 聚合输入、展示字段和时间投影使用实际源列的稳定身份。
                var column = QueryCorpus.confirmedColumn(basis, field);
                if (column == null || protectedColumns.contains(Long.toString(column.columnId()))) {
                    throw QueryFailure.denied();
                }
            }
        }
        boolean procurement = applies(rules, OutputRuleSupport.PROCUREMENT);
        boolean contact = applies(rules, OutputRuleSupport.CUSTOMER_PHONE);
        if (fields.stream()
                .anyMatch(field -> procurement
                                && OutputRuleSupport.procurementValue(field.table() + "." + field.column() + " "
                                        + basis.labels().get(field))
                        || contact && customerPhoneProjection(basis, field))) {
            // 真实投影的任一字段受限时不执行。
            throw QueryFailure.denied();
        }
    }

    /**
     * 指标说明与发布标题也属于交付内容，按同一限制核对。
     */
    void checkDisclosure(List<OutputRuleVO> rules, String... texts) {
        if (applies(rules, OutputRuleSupport.PROCUREMENT)
                        && Arrays.stream(texts).filter(Objects::nonNull).anyMatch(OutputRuleSupport::procurementValue)
                || restrictedContactText(rules, texts)) {
            // 查询说明和标题也属于返回给用户的内容。
            throw QueryFailure.denied();
        }
    }

    /**
     * 使用同一套本地校验保护新结果、历史快照与说明外发。
     */
    void checkResult(List<OutputRuleVO> rules, QueryDataVO data, JsonCodec json) {
        if (rules.isEmpty()) {
            // 无适用限制时保留原结果。
            return;
        }
        if (!supported(rules)) {
            // 历史快照也只能按当前能够识别的规则交付。
            throw BizIllegalException.denied();
        }
        boolean procurement = applies(rules, OutputRuleSupport.PROCUREMENT);
        boolean contact = applies(rules, OutputRuleSupport.CUSTOMER_PHONE);
        if (contact
                && (phoneNumber(data.getScope())
                        || phoneNumber(data.getUnit())
                        || data.getColumns() != null
                                && data.getColumns().stream()
                                        .anyMatch(column -> OutputRuleSupport.customerPhoneField(column.getName())
                                                || OutputRuleSupport.customerPhoneField(column.getLabel())
                                                || phoneNumber(column.getName())
                                                || phoneNumber(column.getLabel())))) {
            // 图表、表格和导出同用的结果元数据也走当前电话限制。
            throw BizIllegalException.denied();
        }
        if (data.getRows() != null
                && data.getRows().stream()
                        .flatMap(List::stream)
                        .filter(Objects::nonNull)
                        .anyMatch(value -> restrictedCell(value, json, procurement, contact))) {
            // 整份结果不交付，避免删行或删值改变原查询含义。
            throw BizIllegalException.denied();
        }
    }

    /**
     * 文本关联金额和 JSON 字段金额都按单元格校验，原值只读。
     */
    private boolean restrictedCell(String value, JsonCodec json, boolean procurement, boolean contact) {
        if (procurement
                        && PROCUREMENT_AMOUNT
                                .matcher(Normalizer.normalize(value, Normalizer.Form.NFKC))
                                .find()
                || contact && phoneNumber(value)) {
            // 普通文本和包含明确金额句子的 JSON 字符串都受限制。
            return true;
        }
        var content = value.stripLeading();
        if (content.startsWith("{") || content.startsWith("[")) {
            // 源库 JSON 与普通文本都以 JDBC 字符串交付，键值关系通过解析取得。
            try {
                var node = json.mapper().readTree(content);
                return procurement && restrictedJson(node, false) || contact && restrictedPhoneJson(node);
            } catch (JacksonException invalidJson) {
                // 以括号开头的普通文本沿用前面的文本校验结果。
                return false;
            }
        }
        return false;
    }

    /**
     * 校验保护字段的真实列名、源端注释和已确认治理语义。
     */
    private boolean customerPhoneProjection(QueryCorpus.Basis basis, Field field) {
        if (OutputRuleSupport.customerPhoneField(field.column())
                || OutputRuleSupport.customerPhoneField(basis.labels().get(field))) {
            // 逻辑标签或物理列直接表达电话时无需依赖模型判定。
            return true;
        }
        var column = QueryCorpus.confirmedColumn(basis, field);
        if (column == null) {
            // 无该列的当前片段确认时由编译器拒绝使用。
            return false;
        }
        var fact = basis.fact("COLUMN", column.columnId());
        return OutputRuleSupport.customerPhoneField(column.sourceComment())
                || fact != null
                        && (OutputRuleSupport.customerPhoneField(fact.getLabel())
                                || OutputRuleSupport.customerPhoneField(
                                        fact.getContent().path("businessName").asText(""))
                                || OutputRuleSupport.customerPhoneField(
                                        fact.getContent().path("meaning").asText("")));
    }

    /**
     * 回复、澄清、结果范围和说明文本检查真实号码，不依赖外层字段名。
     */
    boolean restrictedContactText(List<OutputRuleVO> rules, String... texts) {
        return applies(rules, OutputRuleSupport.CUSTOMER_PHONE)
                && Arrays.stream(texts).anyMatch(this::phoneNumber);
    }

    /**
     * 澄清出现受限号码时只保留继续询问所需的状态。
     */
    String readableClarification(List<OutputRuleVO> rules, String text) {
        return restrictedContactText(rules, text) ? "请补充想查询的业务范围。" : text;
    }

    /**
     * 执行和重新交付共用已验证规则的完整支持判断。
     */
    private boolean supported(List<OutputRuleVO> rules) {
        return rules.stream().allMatch(rule -> OutputRuleSupport.queryExecutable(rule.getContent()));
    }

    /**
     * 收口本轮当前真正生效的规则，避免把电话限制当作采购限制执行。
     */
    private boolean applies(List<OutputRuleVO> rules, String canonical) {
        return rules.stream().anyMatch(rule -> OutputRuleSupport.matches(rule.getContent(), canonical));
    }

    /**
     * 将常见全角格式还原后按电话格式检查实际文本。
     */
    private boolean phoneNumber(String value) {
        if (value == null) {
            // 空字段没有可以披露的号码。
            return false;
        }
        var normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        return PHONE_NUMBER.matcher(normalized).find()
                || LABELED_PHONE_NUMBER.matcher(normalized).find();
    }

    /**
     * 已命名为电话号码的复合字段沿用字段级限制，嵌套值不能借普通列交付。
     */
    private boolean restrictedPhoneJson(JsonNode node) {
        if (node.isObject()) {
            // 读取真正的 JSON 键，处理转义后的名称和嵌套电话字段。
            return node.properties().stream()
                    .anyMatch(entry -> OutputRuleSupport.customerPhoneField(entry.getKey())
                                    && !entry.getValue().isNull()
                            || restrictedPhoneJson(entry.getValue()));
        }
        if (node.isArray()) {
            // 数组中的对象和已解码字符串继续接受同样的限制。
            for (var item : node) {
                if (restrictedPhoneJson(item)) {
                    return true;
                }
            }
        }
        return node.isString() && phoneNumber(node.asString());
    }

    /**
     * 对象键承载采购口径，数组继承上一级口径，普通文本值仍使用金额校验。
     */
    private boolean restrictedJson(JsonNode node, boolean procurement) {
        if (node.isObject()) {
            // 能识别采购含义的键继续约束其下方的值。
            return node.properties().stream().anyMatch(entry -> {
                // 日期元数据必须是确切的标量值，嵌套对象仍需要继续扫描。
                var label = Normalizer.normalize(entry.getKey(), Normalizer.Form.NFKC)
                        .strip();
                var value = entry.getValue();
                return !(procurement && temporalMetadata(label, value))
                        && restrictedJson(
                                value,
                                procurement || PROCUREMENT_LABEL.matcher(label).matches());
            });
        }
        if (node.isArray()) {
            // 数组内的每项保留该数组所在字段的含义。
            for (JsonNode item : node) {
                if (restrictedJson(item, procurement)) {
                    // 任一项确认受限即停止。
                    return true;
                }
            }
            return false;
        }
        if (node.isString()) {
            // 已识别的采购字段也可能把数值存为字符串。
            var value =
                    Normalizer.normalize(node.asString(), Normalizer.Form.NFKC).strip();
            return PROCUREMENT_AMOUNT.matcher(value).find()
                    || procurement && AMOUNT.matcher(value).lookingAt();
        }
        return procurement && node.isNumber();
    }

    /**
     * 按键和值同时核实年份或日期，含金额文本及复合节点继续走原校验。
     */
    private boolean temporalMetadata(String label, JsonNode node) {
        if (!node.isIntegralNumber() && !node.isString()) {
            // 复合节点可能同时含日期和金额，不能整段豁免。
            return false;
        }
        var value = node.isString()
                ? Normalizer.normalize(node.asString(), Normalizer.Form.NFKC).strip()
                : node.asString();
        if (YEAR_FIELD.matcher(label).matches()) {
            // 年份使用四位自然年，币种、单位及金额小数不属于年份。
            return value.matches("[1-9]\\d{3}");
        }
        if (!DATE_FIELD.matcher(label).matches() || !value.matches("\\d{4}-\\d{2}-\\d{2}|\\d{8}")) {
            // 其他标签和数值格式继续沿用采购语义。
            return false;
        }
        try {
            // 验证日历日期，避免把任意八位金额当成日期。
            var format = value.matches("\\d{8}") ? DateTimeFormatter.BASIC_ISO_DATE : DateTimeFormatter.ISO_LOCAL_DATE;
            LocalDate.parse(value, format);
            return true;
        } catch (DateTimeParseException invalid) {
            // 格式与日期都不符时继续走采购值检查。
            return false;
        }
    }

    /**
     * 新旧规则比较包括全部实际修订，避免只比对规则名。
     */
    String signature(List<OutputRuleVO> rules) {
        var revisions = rules.stream()
                .map(rule -> rule.getId() + "/" + rule.getVersion() + "/" + rule.getContent())
                .sorted()
                .toList();
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(String.join("\u0000", revisions).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            // 此环境缺少固定摘要算法，无法继续使用规则签名。
            throw new IllegalStateException("缺少标准规则摘要算法", impossible);
        }
    }
}
