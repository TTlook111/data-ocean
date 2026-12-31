package com.dataocean.module.governance.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;
import com.dataocean.module.governance.entity.vo.GovernanceCandidateVO.Definition;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.MetricCheck;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.MetricDefinition;

import java.util.List;
import java.util.Objects;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;

/**
 * 治理、知识与问数共用同一受认证的正文检查。平台只接收结构化引用及许可。
 */
@Service
public class DefinitionReview {

    /**
     * 只使用平台配置的内部服务身份。
     */
    private final ObjectProvider<RestClient> clients;

    /**
     * 治理未启用时仍可读取平台记录，不在 Java 内解释待确认的正文。
     */
    public DefinitionReview(@Qualifier("governancePythonClient") ObjectProvider<RestClient> clients) {
        this.clients = clients;
    }

    /**
     * 只传递待核验的定义，不携带业务连接、样本、查询历史或模型密钥。
     */
    public record Input(
            String kind,
            String meaning,
            String rule,
            String usage,
            RelationWindows.Window window,
            MetricRulesDTO metricRules,
            List<JoinKey> joinKeys) {}

    /**
     * @param name 该固定列的人工业务名称
     * @param primary 本列是否单独构成完整主键
     * @param referencesPeer 同版目录中本列是否以完整单列外键指向对端列
     */
    public record JoinKey(String name, boolean primary, boolean referencesPeer) {}

    /**
     * 仅用于组装内部核验请求，原始目录不传给 Python。
     *
     * @param structure 同版成功目录中的完整结构
     * @param field 已核实的物理列名
     * @param name 本列确认修订中的业务名称
     */
    public record JoinEndpoint(Structure structure, String field, String name) {

        /**
         * 复合键的单个成员不能证明唯一性或指向对端的完整引用。
         */
        private JoinKey describe(JoinEndpoint peer) {
            var primary = structure.primaryKeys();
            boolean single = primary.size() == 1
                    && primary.get(0).ordinal() == 1
                    && field.equals(primary.get(0).field());
            return new JoinKey(name, single, referencesPeer(peer));
        }

        /**
         * 按实际模式、目标表和完整列身份核实引用方向，不使用候选来源标记代替外键。
         */
        public boolean referencesPeer(JoinEndpoint peer) {
            var object = peer.structure().object();
            String qualified = object.schema() == null || object.schema().isBlank()
                    ? object.name()
                    : object.schema() + "." + object.name();
            return Key.groups(structure.foreignKeys()).stream()
                    .filter(group -> group.size() == 1)
                    .map(group -> group.get(0))
                    .anyMatch(key -> key.ordinal() == 1
                            && field.equals(key.field())
                            && qualified.equals(key.referencedObject())
                            && peer.field().equals(key.referencedField()));
        }
    }

    /**
     * 治理确认、题单和问数只提交完整的一对。缺少任一端时不提供局部证据。
     */
    public static List<JoinKey> joinKeys(JoinEndpoint left, JoinEndpoint right) {
        return left == null || right == null ? List.of() : List.of(left.describe(right), right.describe(left));
    }

    /**
     * 只接受明确的决定。引用仍须与本次获准依赖逐个比对。
     */
    public record Decision(boolean allowed, List<String> references) {}

    /**
     * 正文解释统一使用 Python 的结构化结果。
     */
    public Decision inspect(Definition value, List<JoinKey> keys) {
        // 键对和指标规则来自互斥的候选协议，不能把关联正文当公式树送审。
        boolean relation = value.getPairs() != null && !value.getPairs().isEmpty();
        return inspect(new Input(
                relation ? "RELATION" : "METRIC",
                value.getMeaning(),
                value.getRule(),
                value.getUsage(),
                relation ? RelationWindows.bounds(value.getRelationWindow()) : null,
                value.getMetricRules(),
                relation ? keys : List.of()));
    }

    /**
     * 通信或协议失败不允许继续确认和执行。
     */
    public Decision inspect(Input input) {
        var result = call("definition-review", input, Decision.class);
        if (result.references().stream().anyMatch(ref -> ref == null || ref.isBlank())) {
            throw BizIllegalException.state("治理定义核验返回了无效引用");
        }
        return result;
    }

    /**
     * 固定的治理字段身份，不允许外部传入任意客户端路径。
     */
    public enum Missing {
        purpose,
        rowGrain,
        meaning,
        unit,
        valueDescription,
        timeSemantics,
        timeZoneMode,
        businessTimeZone
    }

    /**
     * 字段确认只包含用户本次提交的定义及当前目录类型。
     */
    public record Content(
            boolean column,
            String nativeType,
            tools.jackson.databind.JsonNode content,
            String comment,
            Boolean nullable) {}

    /**
     * 返回值不包含业务正文。
     */
    public record ContentDecision(List<Missing> missing, List<String> notApplicable) {}

    /**
     * 按类型和确认事实返回尚缺的字段。
     */
    public ContentDecision content(Content input) {
        return call("content-review", input, ContentDecision.class);
    }

    /**
     * 同一源锁内的一页正式指标和前一页已确认的比较回执。
     *
     * @param proposals 本次固定候选顺序
     * @param confirmed 当前页获准读取且仍有效的正式定义
     * @param previous 前页累计决定，首批为空
     * @param complete 当前批次是否可完整核对
     */
    public record MetricReview(
            List<MetricDefinition> proposals,
            List<MetricDefinition> confirmed,
            List<MetricCheck> previous,
            boolean complete) {}

    /**
     * 按原候选顺序返回的 Python 判重回执。
     *
     * @param decisions 累计的正式判重决定
     * @param matches 各候选本页新增命中的正式定义位置，前页已确认重复时为空
     */
    public record MetricReviewResult(List<MetricCheck> decisions, List<List<Integer>> matches) {}

    /**
     * 只核对回执数量与类型，公式、字段及业务约束的比较由 Python 完成。
     */
    public MetricReviewResult compareMetrics(MetricReview input) {
        var result = call("metric-review", input, MetricReviewResult.class);
        if (result.decisions().size() != input.proposals().size()
                || result.matches().size() != input.proposals().size()
                || result.decisions().stream().anyMatch(Objects::isNull)) {
            throw BizIllegalException.state("指标判重返回了无效结果");
        }
        for (int index = 0; index < result.decisions().size(); index++) {
            // 只核对证据引用的授权位置，以及前页已核实回执的连续性。
            var decision = result.decisions().get(index);
            var matches = result.matches().get(index);
            boolean prior = !input.previous().isEmpty() && input.previous().get(index) == MetricCheck.DUPLICATE;
            boolean duplicate = decision == MetricCheck.DUPLICATE;
            // 已知授权范围不完整或前页未核全，只能维持待核实，或由 Python 提供真实命中引用。
            boolean incomplete = !input.complete()
                    || !input.previous().isEmpty() && input.previous().get(index) == MetricCheck.UNVERIFIED;
            if (matches == null
                    || prior && !duplicate
                    || incomplete && decision == MetricCheck.DISTINCT
                    || matches.size() != (duplicate && !prior ? 1 : 0)
                    || matches.stream()
                            .anyMatch(value -> value == null
                                    || value < 0
                                    || value >= input.confirmed().size())) {
                throw BizIllegalException.state("指标判重返回了无效引用");
            }
        }
        return result;
    }

    /**
     * 严格按照约定的回包解析，不接受调用端提供的服务地址。
     */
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
                    var result = JsonCodec.readRequired(bytes, type);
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
