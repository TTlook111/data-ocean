package com.dataocean.module.knowledge.service;

import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceSourceRows;
import com.dataocean.module.datasource.service.GovernanceSourceRows.Count;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.governance.entity.vo.GovernanceCandidateVO.Definition;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.DefinitionReview.JoinEndpoint;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.governance.service.MetricFormula;
import com.dataocean.module.governance.service.MetricRules;
import com.dataocean.module.governance.service.RelationWindows;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestDraftDTO.CountRule;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;

import java.sql.SQLException;
import java.util.List;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 从冻结且实际召回的治理依据构造首个事项的受控去重计数。
 */
@Service
@RequiredArgsConstructor
public class KnowledgeValidationQuery {

    /**
     * 当前成功目录提供确切对象和字段名。
     */
    private final GovernanceCatalog catalog;

    /**
     * 指标和关联必须仍为确切审核修订。
     */
    private final GovernanceKnowledgeService governance;

    /**
     * 复用只读账号和固定来源连接。
     */
    private final GovernanceSourceRows rows;

    /**
     * 对确认定义按既有类型解码。
     */
    private final JsonCodec json;

    /**
     * 与正式确认共用 Python 的限制条件结论。
     */
    private final DefinitionReview review;

    /**
     * 审核时检查文档依据能否组成当前支持的执行条件，无需连接业务源。
     */
    public void verify(Source source, List<Reference> evidence, CountRule rule) {
        resolve(source, evidence, rule);
    }

    /**
     * 运行时使用实际召回的依据解析同一条件，再用只读账号执行。
     */
    public Count execute(Source source, List<Reference> evidence, CountRule rule) throws SQLException {
        var plan = resolve(source, evidence, rule);
        return rows.countDistinct(
                source,
                plan.primary(),
                plan.key(),
                plan.detail(),
                plan.foreign(),
                plan.filter(),
                rule.getCategoryValue());
    }

    /**
     * 只接受双表单键关联、主键去重计数和主表字段等值过滤。
     */
    private CountPlan resolve(Source source, List<Reference> evidence, CountRule rule) {
        var filter = reference(source, evidence, "COLUMN", rule.getCategoryId());
        var metric = definition(source, reference(source, evidence, "METRIC", rule.getMetricId()));
        var relation = definition(source, reference(source, evidence, "RELATION", rule.getRelationId()));
        var window = RelationWindows.bounds(relation.getRelationWindow());
        if (window == null || !window.unrestricted()) {
            // 计数题只绑定分类值，没有可用于证明关联适用的业务日期。
            throw BizIllegalException.invalid("自动计数题只支持适用范围已核实且不限日期的关联");
        }
        if (relation.getPairs() == null
                || relation.getPairs().size() != 1
                || metric.getFields() == null
                || metric.getRule() == null) {
            // 其他关联形状没有获准执行计划。
            throw unsupported();
        }
        var links = relation.getPairs().get(0);
        var left = reference(source, evidence, "COLUMN", links.left());
        var right = reference(source, evidence, "COLUMN", links.right());
        var key = left.objectId() == filter.objectId() ? left : right;
        var foreign = key == left ? right : left;
        if (key.objectId() != filter.objectId()
                || foreign.objectId() == key.objectId()
                || !metric.getFields().containsAll(List.of(links.left(), links.right(), rule.getCategoryId()))) {
            // 不能用另一张表、数量关系或未审核的列推导执行条件。
            throw unsupported();
        }
        var primary = catalog.current(source, key.objectId());
        var detail = catalog.current(source, foreign.objectId());
        String keyName = column(primary, key);
        String filterName = column(primary, filter);
        String foreignName = column(detail, foreign);
        // 使用本轮实际命中的两端修订。与治理和问数共用目录证据，不能用题干或字段标签补齐。
        var keys = DefinitionReview.joinKeys(
                endpoint(source, primary, key, keyName), endpoint(source, detail, foreign, foreignName));
        if (!review.inspect(relation, keys).allowed()) {
            // 键声明之外的额外条件仍由 Python 独立判定。
            throw BizIllegalException.invalid("自动计数题只支持适用范围已核实且不限日期的关联");
        }
        var rules = metric.getMetricRules();
        if (!MetricRules.complete(
                        rules,
                        id -> rule.getCategoryId().equals(id)
                                ? primary.column(filter.targetId()).nativeType()
                                : null)
                || !"NONE".equals(rules.getDateMode())
                || "COLUMN".equals(rules.getUnitMode())
                || rules.getFixedFilters().stream()
                        .anyMatch(condition -> !rule.getCategoryValue().equals(condition.getValue()))) {
            // 当前数值题只执行一个等值条件，不能略过指标确认的其他日期、币种或固定筛选。
            throw unsupported();
        }
        var primaryShape = primary.observation().structure();
        var object = primaryShape.object();
        var primaryKeys = primaryShape.primaryKeys();
        var formula = MetricFormula.parse(metric.getRule());
        String field = object.name() + "." + keyName;
        String qualified = object.schema() == null || object.schema().isBlank() ? field : object.schema() + "." + field;
        if (primaryKeys.size() != 1
                || !keyName.equals(primaryKeys.get(0).field())
                || formula == null
                || !"COUNT_DISTINCT".equals(formula.operation())
                || !MetricFormula.references(formula.fields().get(0), qualified)) {
            // 指标只作已审核语义的白名单检查，原公式不发送给 JDBC。
            throw unsupported();
        }
        return new CountPlan(object, keyName, detail.observation().structure().object(), foreignName, filterName);
    }

    /**
     * 从本次文档或实际召回片段的同版引用中找到真实依据。
     */
    private Reference reference(Source source, List<Reference> evidence, String kind, String id) {
        long target = Ids.parse(id);
        return evidence.stream()
                .filter(item -> item.sourceId() == source.id() && kind.equals(item.kind()) && item.targetId() == target)
                .findFirst()
                .orElseThrow(this::unsupported);
    }

    /**
     * 从类型化治理接口读取固定定义并检查修订身份。
     */
    private Definition definition(Source source, Reference ref) {
        return json.read(fact(source, ref).getContent().toString(), Definition.class);
    }

    /**
     * 只取题单命中且未更换结构的业务名称，旧确认不得从当前列同名借用。
     */
    private JoinEndpoint endpoint(Source source, Entry entry, Reference ref, String column) {
        var value = fact(source, ref);
        if (Ids.parse(value.getStructureRevisionId()) != ref.structureRevisionId()) {
            // 目录和确认必须能同时指向命中的列修订。
            throw unsupported();
        }
        return new JoinEndpoint(
                entry.observation().structure(),
                column,
                value.getContent().path("businessName").asString(""));
    }

    /**
     * 关联、指标和端点均按本次证据的确切修订取用。
     */
    private GovernanceFactVO fact(Source source, Reference ref) {
        var fact = governance.require(
                source, new GovernanceTarget(source.id(), ref.objectId(), ref.kind(), ref.targetId()));
        if (Ids.parse(fact.getRevisionId()) != ref.factRevisionId() || fact.getGeneration() != ref.generation()) {
            // 执行依据变化后只能回到新候选。
            throw unsupported();
        }
        return fact;
    }

    /**
     * 当前目录字段必须与冻结的确切结构相同。
     */
    private String column(Entry entry, Reference ref) {
        var column = entry == null ? null : entry.column(ref.targetId());
        if (column == null
                || entry.retired()
                || entry.id() != ref.objectId()
                || entry.generation() != ref.generation()
                || column.revisionId() != ref.structureRevisionId()) {
            // 不使用含义不确定、消失或替代的列。
            throw unsupported();
        }
        return column.name();
    }

    /**
     * 向验证编排提供可控的条件错误。
     */
    private BizIllegalException unsupported() {
        return BizIllegalException.invalid("请选用文档中已确认的主键去重指标、单键关联及主表筛选字段");
    }

    /**
     * 已核实的查询对象与列名。执行时由只读源适配器绑定筛选值。
     */
    private record CountPlan(ObjectRef primary, String key, ObjectRef detail, String foreign, String filter) {}
}
