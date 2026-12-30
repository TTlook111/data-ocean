package com.dataocean.infrastructure;

import java.util.List;

import org.springframework.stereotype.Component;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

import lombok.RequiredArgsConstructor;

/**
 * 通过应用统一 JSON 配置处理已声明类型，拒绝悄悄接纳未知字段。
 */
@Component
@RequiredArgsConstructor
public class JsonCodec {

    /**
     * 模型输出和正文不能提供任意额外字段、重复键或宽松类型。
     */
    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .withCoercionConfig(
                    LogicalType.Textual, config -> config.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                            .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    /**
     * 仅用于每个字段都必须明确给出的内部核对回执，普通持久化对象仍按原配置读取。
     */
    public static <T> T readRequired(byte[] value, Class<T> type) {
        return STRICT.readerFor(type)
                .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
                .readValue(value);
    }

    /**
     * 队列的结果与错误字段按状态可空，仍须拒绝重复键、未声明字段和隐式类型转换。
     */
    public static <T> T readStrict(byte[] value, Class<T> type) {
        return STRICT.readValue(value, type);
    }

    /**
     * 统一的明确类型 JSON 编解码适配。
     */
    private final JsonMapper json;

    /**
     * 写出统一结构或编码明确类型数据，I/O 失败由允许处理的边界承接。
     */
    public String write(Object value) {
        return json.writeValueAsString(value);
    }

    /**
     * 按明确目标类型读取受控 JSON，不以任意 Map 绕过业务结构。
     */
    public <T> T read(String value, Class<T> type) {
        return json.readValue(value, type);
    }

    /**
     * 按明确字符串集合类型读取受控角色快照。
     */
    public List<String> strings(String value) {
        return json.readValue(value, new TypeReference<List<String>>() {});
    }

    /**
     * 提供同一份已配置 JSON 映射器用于明确节点规范化。
     */
    public JsonMapper mapper() {
        return json;
    }
}
