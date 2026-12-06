package com.dataocean.module.query.service;

import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;

/**
 * 从当前发布的字段治理读取用户可以使用的名称和取值。
 */
final class QueryAliases {

    /**
     * 单纯数字没有字段身份，可能属于日期或计量规格。
     */
    private static final Pattern NUMBER = Pattern.compile("[+-]?\\d+(?:\\.\\d+)?");

    /**
     * 判断候选值是否需要原话的字段证明。
     */
    static boolean numericLiteral(String value) {
        return value != null && NUMBER.matcher(value).matches();
    }

    /**
     * 只匹配独立的已确认别名，避免反向推断相似对象。
     */
    static boolean matches(JsonNode content, String value) {
        return value != null && names(content).anyMatch(value.strip()::equalsIgnoreCase);
    }

    /**
     * 保留业务说明中的原字面量，由治理录入者明确声明同义表达。
     */
    static Stream<String> names(JsonNode content) {
        return Arrays.stream(content.path("queryAliases").asText("").split("[\\r\\n;；]+"))
                .map(String::strip)
                .filter(alias -> !alias.isBlank());
    }

    /**
     * 仅提供无状态的别名解析。
     */
    private QueryAliases() {}
}
