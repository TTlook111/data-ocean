package com.dataocean.module.governance.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.governance.entity.vo.GovernanceCandidateVO.Definition;

import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 治理、知识与问数共用同一受认证的正文检查。平台只接收结构化引用及许可。
 */
@Service
public class DefinitionReview {
    /** 模型输出和正文不能提供任意额外字段、重复键或宽松类型。 */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(
                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                            DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    /** 只使用平台配置的内部服务身份。 */
    private final ObjectProvider<RestClient> clients;

    /** 治理未启用时仍可读取平台记录，不在 Java 内解释待确认的正文。 */
    public DefinitionReview(@Qualifier("governancePythonClient") ObjectProvider<RestClient> clients) {
        this.clients = clients;
    }

    /** 只传递待核验的定义，不携带业务连接、样本、查询历史或模型密钥。 */
    public record Input(String meaning, String rule, String usage, RelationWindows.Window window) {}

    /** 只接受明确的决定。引用仍须与本次获准依赖逐个比对。 */
    public record Decision(boolean allowed, List<String> references) {}

    /** 正文解释统一使用 Python 的结构化结果。 */
    public Decision inspect(Definition value) {
        return inspect(new Input(
                value.getMeaning(),
                value.getRule(),
                value.getUsage(),
                RelationWindows.bounds(value.getRelationWindow())));
    }

    /** 通信或协议失败不允许继续确认和执行。 */
    public Decision inspect(Input input) {
        var result = call("definition-review", input, Decision.class);
        if (result.references().stream().anyMatch(ref -> ref == null || ref.isBlank())) {
            throw BizIllegalException.state("治理定义核验返回了无效引用");
        }
        return result;
    }

    /** 固定的治理字段身份，不允许外部传入任意客户端路径。 */
    public enum Missing {
        purpose,
        rowGrain,
        meaning,
        unit,
        valueDescription,
        timeSemantics,
        businessTimeZone
    }

    /** 字段确认只包含用户本次提交的定义及当前目录类型。 */
    public record Content(boolean column, String nativeType, tools.jackson.databind.JsonNode content, String comment) {}

    /** 返回值不包含业务正文。 */
    public record ContentDecision(List<Missing> missing) {}

    /** 按类型和确认事实返回尚缺的字段。 */
    public ContentDecision content(Content input) {
        return call("content-review", input, ContentDecision.class);
    }

    /** 严格按照约定的回包解析，不接受调用端提供的服务地址。 */
    private <T> T call(String path, Object input, Class<T> type) {
        var client = clients.getIfAvailable();
        if (client != null) {
            try {
                var bytes = client.post()
                        .uri("/internal/v1/tasks/governance/" + path)
                        .body(input)
                        .retrieve()
                        .body(byte[].class);
                if (bytes != null) {
                    var result = JSON.readValue(bytes, type);
                    if (result != null) {
                        return result;
                    }
                }
            } catch (RestClientException | JacksonException failure) {
                // 不向日志写入正文或上游响应。
                throw BizIllegalException.state("治理定义核验暂不可用，请稍后重试");
            }
        }
        throw BizIllegalException.state("治理定义核验暂不可用，请检查 Python 服务");
    }
}
