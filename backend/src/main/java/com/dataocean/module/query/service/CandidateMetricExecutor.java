package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.service.MetricFormula;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO.Point;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Reference;
import com.dataocean.module.knowledge.service.KnowledgeMetricExecutor;
import com.dataocean.module.knowledge.service.KnowledgeReferences;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * 对未发布候选使用已核验的章节、正式指标编译器及只读 JDBC。无需建立正式发布绑定。
 */
@Component
@RequiredArgsConstructor
class CandidateMetricExecutor implements KnowledgeMetricExecutor {

    /**
     * 当前成功目录提供真实对象与字段。
     */
    private final GovernanceCatalog catalog;

    /**
     * 每次核对确切治理修订、来源和世代。
     */
    private final KnowledgeReferences references;

    /**
     * 与正式问数相同的受控编译、连接及结果读取。
     */
    private final QueryJdbc jdbc;

    /**
     * 结构化结果的披露复核。
     */
    private final JsonCodec json;

    /**
     * 采用正式问数的输出规则和实际投影核验。
     */
    private final QueryOutput output = new QueryOutput();

    /**
     * 审核时验证可执行的指标，回看时同时复核当前查看人的投影及单位限制。
     */
    @Override
    public void verify(
            Source source,
            List<Reference> evidence,
            KnowledgeMetricRuleDTO rule,
            List<OutputRuleVO> limits,
            String... displayedUnits) {
        prepare(source, evidence, rule, limits);
        try {
            output.checkDisclosure(limits, displayedUnits);
        } catch (QueryFailure denied) {
            throw BizIllegalException.denied();
        }
    }

    /**
     * 使用本次运行的预算和执行资格查询业务源，只返回核验后的观测及模板。
     */
    @Override
    public Observation execute(
            Source source,
            List<Reference> evidence,
            KnowledgeMetricRuleDTO rule,
            List<OutputRuleVO> limits,
            int budgetSeconds,
            Runnable permit)
            throws SQLException {
        var compiled = prepare(source, evidence, rule, limits);
        var result = new AtomicReference<QueryDataVO>();
        try {
            // 单题只发一次受控查询，源账号检查后才核对本次运行的派发资格。
            jdbc.execute(
                    source, UUID.randomUUID().toString(), compiled, budgetSeconds, session -> permit.run(), data -> {
                        // 数据列提供的动态单位也在本轮实际输出范围内。
                        output.checkDisclosure(limits, Objects.toString(data.getUnit(), ""));
                        output.checkResult(limits, data, json);
                        result.set(data);
                        return true;
                    });
        } catch (QueryFailure failed) {
            // 混合单位、无法披露或快照不完整都不能产生通过结论。
            throw new SQLException("METRIC_RESULT_UNAVAILABLE");
        }
        return new Observation(observed(rule, result.get()), compiled.sql());
    }

    /**
     * 各候选章节独立确认完整计划，不从不同章节拼造可执行证据。
     */
    private QuerySql.Compiled prepare(
            Source source, List<Reference> evidence, KnowledgeMetricRuleDTO rule, List<OutputRuleVO> limits) {
        var sections = references.readVerified(source, evidence).entrySet().stream()
                .collect(Collectors.groupingBy(entry -> entry.getKey().sectionIndex()));
        var directories = new HashMap<Long, GovernanceCatalog.Entry>();
        QuerySql.Compiled selected = null;
        for (var section : sections.entrySet()) {
            // 仅处理该稳定指标确实列入的章节。
            if (section.getValue().stream()
                    .noneMatch(entry -> "METRIC".equals(entry.getKey().kind())
                            && Objects.equals(Ids.text(entry.getKey().targetId()), rule.getMetricId()))) {
                continue;
            }
            Basis basis;
            QuerySql.Compiled compiled;
            try {
                basis = QueryCorpus.assemble(
                        source,
                        null,
                        section.getKey(),
                        "",
                        section.getValue(),
                        id -> directories.computeIfAbsent(id, key -> catalog.current(source, key)));
                compiled = compile(basis, rule);
            } catch (QueryFailure incomplete) {
                // 仍可核对同一候选命中的其他完整章节。
                continue;
            }
            try {
                output.checkProjection(limits, basis, compiled.projection());
                output.checkDisclosure(
                        limits,
                        compiled.scope(),
                        compiled.columns().get(compiled.columns().size() - 1).getLabel(),
                        Objects.toString(compiled.unit(), ""));
            } catch (QueryFailure denied) {
                throw BizIllegalException.denied();
            }
            if (selected != null
                    && (!selected.sql().equals(compiled.sql())
                            || !selected.parameters().equals(compiled.parameters())
                            || !Objects.equals(selected.unit(), compiled.unit()))) {
                throw BizIllegalException.invalid("候选章节给出的业务指标口径不一致");
            }
            selected = compiled;
        }
        if (selected == null) {
            throw BizIllegalException.invalid("候选章节缺少该指标所需的确认公式、日期、筛选字段或有效关联");
        }
        return selected;
    }

    /**
     * 日期列、运算和物理字段来自指标本身，用户只能固定已确认条件。
     */
    private QuerySql.Compiled compile(Basis basis, KnowledgeMetricRuleDTO rule) {
        var metric = basis.fact("METRIC", Ids.parse(rule.getMetricId()));
        var rules = QuerySql.confirmedMetricRules(basis, metric);
        var formula = MetricFormula.parse(metric.getContent().path("rule").asText());
        if (rules == null
                || !"BUSINESS_DAY".equals(rules.getDateMode())
                || formula == null
                || !List.of("SUM", "SUM_DIFFERENCE").contains(formula.operation())) {
            throw QueryFailure.knowledge();
        }
        var fields = new ArrayList<Field>();
        for (var reference : formula.fields()) {
            // 必须在该指标已确认的字段依赖中唯一定位，支持模式限定。
            var matches = metric.getDependencies().stream()
                    .filter(dep -> "COLUMN".equals(dep.getKind()))
                    .map(dep -> basis.fields().get(dep.getTargetId()))
                    .filter(Objects::nonNull)
                    .filter(field -> {
                        var table = basis.tables().get(field.table());
                        if (table == null) {
                            // 只有字段引用而未确认所属表时，不能作为公式输入。
                            return false;
                        }
                        var schema =
                                table.entry().observation().structure().object().schema();
                        var physical = field.table() + "." + field.column();
                        return MetricFormula.references(
                                reference, schema == null || schema.isBlank() ? physical : schema + "." + physical);
                    })
                    .distinct()
                    .toList();
            if (matches.size() != 1) {
                // 同名或缺失的物理列都不能替代被审核的公式输入。
                throw QueryFailure.knowledge();
            }
            fields.add(matches.get(0));
        }
        var day = basis.fields().get(rules.getDateFieldId());
        var filters = new ArrayList<Condition>();
        if (rule.getFilters() != null) {
            for (var filter : rule.getFilters()) {
                // 业务日期只使用题单的固定窗口，不能被额外筛选覆盖或悄悄忽略。
                var field = basis.fields().get(filter.getFieldId());
                if (field == null || field.equals(day)) {
                    throw QueryFailure.knowledge();
                }
                filters.add(new Condition(field, filter.getValue()));
            }
        }
        var time = new TimeSelection(
                day,
                rule.getFromDate().equals(rule.getToDate()) ? "DAY" : "TREND",
                rule.getFromDate().toString(),
                rule.getToDate().toString(),
                false);
        var plan = new Plan("READY", null, null, formula.operation(), metric.getLabel(), null, fields, filters, time);
        var sql = new QuerySql();
        if (!Objects.equals(sql.metric(basis, plan).getRevisionId(), metric.getRevisionId())) {
            // 同名指标须能定位回本次题单选中的确切修订。
            throw QueryFailure.knowledge();
        }
        // 商品范围从人工审核的绑定参数或指标固定条件取得，沿用正式问数的单品要求。
        sql.checkProductCodes(
                basis,
                sql.applyMetricFilters(basis, plan),
                "",
                new QueryProtocol.Memory(null, List.of(), List.of()),
                filters);
        return jdbc.compile(basis, plan);
    }

    /**
     * 将实际日期映射到冻结窗口，SQL 空值和无返回行分别记录，异常日期绝不忽略。
     */
    static KnowledgeMetricValuesDTO observed(KnowledgeMetricRuleDTO rule, QueryDataVO data) throws SQLException {
        boolean single = rule.getFromDate().equals(rule.getToDate());
        if (data == null || data.isTruncated() || single && data.getRows().size() != 1) {
            throw new SQLException("INVALID_METRIC_ROWS");
        }
        var points = new HashMap<LocalDate, Point>();
        for (var row : data.getRows()) {
            if (row.size() != (single ? 1 : 2) || !single && row.get(0) == null) {
                throw new SQLException("INVALID_METRIC_SHAPE");
            }
            try {
                // 日期和数值均来自 JDBC；拒绝不可比较的非有限数或重复日期。
                var date = single ? rule.getFromDate() : LocalDate.parse(row.get(0));
                var value = row.get(row.size() - 1);
                if (value != null) {
                    // 验证数值可精确比较，显示仍使用驱动返回的原文。
                    new BigDecimal(value);
                }
                if (date.isBefore(rule.getFromDate())
                        || date.isAfter(rule.getToDate())
                        || points.put(date, new Point(date, value == null ? "NULL" : "VALUE", value)) != null) {
                    throw new SQLException("INVALID_METRIC_DAY");
                }
            } catch (java.time.DateTimeException | NumberFormatException invalid) {
                throw new SQLException("INVALID_METRIC_VALUE");
            }
        }
        var ordered = rule.getFromDate()
                .datesUntil(rule.getToDate().plusDays(1))
                .map(date -> points.getOrDefault(date, new Point(date, "MISSING", null)))
                .toList();
        return new KnowledgeMetricValuesDTO(Objects.toString(data.getUnit(), ""), ordered);
    }
}
