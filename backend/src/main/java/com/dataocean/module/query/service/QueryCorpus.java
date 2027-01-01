package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.governance.service.MetricFormula;
import com.dataocean.module.governance.service.SemanticCatalog;
import com.dataocean.module.knowledge.service.KnowledgeBuildWire.Evidence;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex.Chunk;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.PinnedEvidence;
import com.dataocean.module.model.service.ModelRegistry;
import com.dataocean.module.model.service.ModelRegistry.RevisionReference;
import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO;
import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO.ConfirmedMetricRules;
import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO.Metric;
import com.dataocean.module.query.entity.vo.QueryEvidenceVO;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Fragment;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.Index;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryTableSelection.Name;
import com.dataocean.module.query.service.QueryTableSelection.Scope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongFunction;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 从权威正式索引和固定治理引用解析本次可用的查询语料。
 */
@Service
@RequiredArgsConstructor
public class QueryCorpus {

    /**
     * 冻结发布与模型规划分开限额，索引按批检索，明细只交给授权候选。
     */
    private static final int MAX_QUERY_BINDINGS = 256;

    /**
     * 存储读取的固定页宽，与模型窗口独立。
     */
    private static final int BINDING_PAGE = 9;

    /**
     * 规划模型最多接收八份片段。
     */
    static final int MAX_PLAN_EVIDENCE = 8;

    /**
     * 读取同源正式入口及固定发布的实际片段。
     */
    private final KnowledgeQueryIndex publishedIndex;

    /**
     * 复用当前治理禁止及正式知识使用控制。
     */
    private final KnowledgeVersionService versions;
    /**
     * 源端可信结构和实际标识。
     */
    private final GovernanceCatalog catalog;
    /**
     * 固定向量模型修订的回读标识。
     */
    private final ModelRegistry models;
    /**
     * 已持久化的治理证据。
     */
    private final JsonCodec json;

    /**
     * 仅在受限列未被本轮章节引用时核对其当前确认名称，不能用来扩展可查询字段。
     */
    private final GovernanceKnowledgeService governance;

    /**
     * 纯计算核权只需要字段称呼和平台判定的限制状态。
     *
     * @param column 同版目录中的列名
     * @param name 已确认的业务名称
     * @param aliases 确认别名原文
     * @param restricted 当前规则是否限制该稳定列
     */
    record OutputColumn(String column, String name, String aliases, boolean restricted) {}

    /**
     * 核对当前召回表内的受限字段，保留已发布的其他列名供 Python 排除歧义。
     */
    List<OutputColumn> outputColumns(long source, List<Basis> bases, Set<Long> restricted) {
        var columns = new LinkedHashSet<OutputColumn>();
        var missing = new LinkedHashMap<Long, GovernanceCatalog.Entry>();
        var found = new LinkedHashSet<Long>();
        for (var basis : bases) {
            // 拒绝混入其他来源的目录或确认修订。
            if (basis.source().id() != source) {
                throw QueryFailure.denied();
            }
            for (var table : basis.tables().values()) {
                // 只按权威稳定编号关联规则，不使用规则名称或用户原话猜测列。
                for (var column : table.entry().columns()) {
                    long id = column.columnId();
                    var fact = basis.fact("COLUMN", id);
                    if (fact != null) {
                        // 同版已核实的正式引用优先，其他列只用于消歧。
                        columns.add(outputColumn(column, fact, restricted.contains(id)));
                        found.add(id);
                    } else if (restricted.contains(id)) {
                        // 各召回片段都无此列时才读取治理，禁止改变原有证据。
                        missing.putIfAbsent(id, table.entry());
                    }
                }
            }
        }
        missing.keySet().removeAll(found);
        missing.forEach((id, entry) -> {
            // 所有片段已核实同源，缺少章节时只读该受限列，不交给规划或生成。
            var column = entry.column(id);
            try {
                // 现行确认需与当前成功目录的世代和列修订一致。
                var fact = governance.require(bases.get(0).source(), GovernanceTarget.column(source, entry.id(), id));
                if (fact.getGeneration() == entry.generation()
                        && Ids.text(column.revisionId()).equals(fact.getStructureRevisionId())) {
                    // 同一字段在多个片段出现时也只追加一次。
                    columns.add(outputColumn(column, fact, true));
                }
            } catch (BizIllegalException unavailable) {
                // 无确认或已失效时保留原工作流判断，撤权和服务异常不能降级。
                if (unavailable.getCode() != ErrorCode.DEPENDENCY_STALE.getCode()
                        && unavailable.getCode() != ErrorCode.RESOURCE_NOT_FOUND.getCode()) {
                    // 非失效类错误保留原有授权和故障语义。
                    throw unavailable;
                }
            }
        });
        return columns.stream().anyMatch(OutputColumn::restricted) ? List.copyOf(columns) : List.of();
    }

    /**
     * 限制纯核权输入，不传业务值、技术编号、原始注释及其他治理正文。
     */
    private OutputColumn outputColumn(Column column, GovernanceFactVO fact, boolean restricted) {
        var content = fact.getContent();
        return new OutputColumn(
                column.name(),
                content.path("businessName").asString(""),
                content.path("queryAliases").asString(""),
                restricted);
    }

    /**
     * 按发布编号扫描当前绑定，可用版本才计入本轮检索上限。
     */
    public List<Long> bindings(long source) {
        return bindings(source, null);
    }

    /**
     * 候选问数只替换本次文档的原生效位，其余已授权知识与正式问数保持一致。
     */
    List<Long> bindings(long source, PinnedEvidence trial) {
        var allowed = new ArrayList<Long>();
        if (trial != null) {
            // 临时身份仅限对应的同源审核题。
            if (trial.source().id() != source || trial.binding().sourceId() != source) {
                throw QueryFailure.denied();
            }
            allowed.add(trial.binding().id());
        }
        Long before = null;
        int pageSize = BINDING_PAGE;
        while (true) {
            // 只按已读取的最小编号推进，跳过不可用版本后仍可读取更早的有效发布。
            var rows = publishedIndex.current(source, before, pageSize);
            for (var row : rows) {
                if (trial != null && row.scopeId() == trial.binding().scopeId()) {
                    // 同一范围禁止同时检索旧版和待发版。
                    continue;
                }
                try {
                    // 暂停、撤下、待核实和禁止的版本不进入外发及召回语料。
                    versions.requireForQuery(source, row.id());
                } catch (BizIllegalException unavailable) {
                    // 保留已收集的其他可用版本。
                    continue;
                }
                if (allowed.size() == MAX_QUERY_BINDINGS || allowed.contains(row.id())) {
                    // 超出冻结预算或重复页不能默默舍弃。
                    throw QueryFailure.resource();
                }
                allowed.add(row.id());
            }
            if (rows.size() < pageSize) {
                // 最后一页也已核完，可固定当次的有效版本。
                return allowed;
            }
            long cursor = rows.get(rows.size() - 1).id();
            if (before != null && cursor >= before) {
                // 即使该页全部失效也不能在同一游标无限扫描。
                throw QueryFailure.resource();
            }
            before = cursor;
        }
    }

    /**
     * 继续使用原任务固定的生效入口，任何一项失效都要求结束旧流程。
     */
    public List<Index<RevisionReference>> indexes(long source, List<Long> frozen) {
        return indexes(source, frozen, null);
    }

    /**
     * 模型只看到同版索引和摘要，看不到标准规则与参考值。
     */
    List<Index<RevisionReference>> indexes(long source, List<Long> frozen, PinnedEvidence trial) {
        var allowed = new ArrayList<Index<RevisionReference>>();
        for (var id : frozen) {
            var binding = trial != null && trial.binding().id() == id
                    ? trial.binding()
                    : versions.requirePinnedForQuery(source, id);
            String fingerprint = publishedIndex.fingerprint(binding);
            var chunks = verifiedChunks(binding);
            if (fingerprint == null) {
                // 正式索引必须保留确切候选身份。
                throw QueryFailure.technical();
            }
            allowed.add(new Index<>(
                    Ids.text(binding.id()),
                    Ids.text(binding.candidateId()),
                    Ids.text(binding.documentRevisionId()),
                    fingerprint,
                    binding.collectionName(),
                    chunks.stream()
                            .map(chunk -> new Fragment(chunk.ordinal(), chunk.digest()))
                            .toList(),
                    models.revisionReference(binding.embeddingRevisionId())));
        }
        return allowed;
    }

    /**
     * 按实际库表身份补查本轮冻结的发布。匹配后仍用常规依据复核正文。
     */
    Scope targetedScope(long sourceId, List<Long> frozen, List<Basis> recalled, Set<Name> requested) {
        return targetedScope(sourceId, frozen, recalled, requested, null);
    }

    /**
     * 指定表补检索与第一次检索使用完全相同的隔离绑定。
     */
    Scope targetedScope(
            long sourceId, List<Long> frozen, List<Basis> recalled, Set<Name> requested, PinnedEvidence trial) {
        var source = catalog.source(sourceId, false);
        var directories = new HashMap<Long, GovernanceCatalog.Entry>();
        var available = new ArrayList<TableHit>();
        for (var id : frozen) {
            // 撤权或发布失效时，不能用旧冻结结果继续外发。
            var binding = trial != null && trial.binding().id() == id
                    ? trial.binding()
                    : versions.requirePinnedForQuery(sourceId, id);
            for (var chunk : verifiedChunks(binding)) {
                // 根据固定片段实际发布的对象证据建立补查入口。
                var tables = new ArrayList<Name>();
                for (var evidence : json.read(chunk.evidence(), Evidence[].class)) {
                    // 只有已发布的表级证据才可用来定位候选。
                    if ("TABLE".equals(evidence.kind())) {
                        // 缓存当前源目录身份，不从用户输入拼接定位语句。
                        var entry = directories.computeIfAbsent(
                                Ids.parse(evidence.objectId()), objectId -> catalog.current(source, objectId));
                        if (entry != null && !entry.retired() && entry.generation() == evidence.generation()) {
                            // 已变更世代的旧片段不能补齐用户当前指定的对象。
                            tables.add(QueryTableSelection.name(
                                    entry.observation().structure().object()));
                        }
                    }
                }
                available.add(new TableHit(new Hit(Ids.text(id), chunk.ordinal(), chunk.digest()), Set.copyOf(tables)));
            }
        }
        if (requested.isEmpty()) {
            // 定向查表没有定位到对象时保留已有排序，不使用数量线索替代物理对象。
            return new Scope(recalled, Set.of());
        }
        var matches = available.stream()
                .filter(hit -> hit.tables().containsAll(requested))
                .toList();
        if (matches.size() > MAX_PLAN_EVIDENCE) {
            // 无法在现有证据预算内核对全部精确候选时，保留资源不足状态。
            throw QueryFailure.resource();
        }
        var verified = bases(sourceId, matches.stream().map(TableHit::hit).toList(), trial);
        return QueryTableSelection.matchingScope(verified, requested).orElseThrow(QueryFailure::knowledge);
    }

    /**
     * 记录固定片段身份和确切的表名，补查后仍使用常规依据复核。
     */
    private record TableHit(Hit hit, Set<Name> tables) {}

    /**
     * 复用已验证的构建片段清单，召回和补查均按同一发布代次定位。
     */
    private List<Chunk> verifiedChunks(Binding binding) {
        var chunks = publishedIndex.verifiedChunks(binding);
        if (chunks.isEmpty()) {
            // 发布索引损坏属于技术失败，不能误判为没有相关知识。
            throw QueryFailure.technical();
        }
        return chunks;
    }

    /**
     * 承接已授权的历史查询时，保障上次实际使用的章节不会被候选限额挤掉。
     * 固定绑定、构建和文档修订必须同时匹配，缺失时只可从同一固定发布补读。
     */
    List<Basis> retainHistory(long source, List<Long> frozen, List<Basis> recalled, QueryUsage usage) {
        if (usage == null || usage.knowledge() == null || usage.knowledge().isEmpty()) {
            throw QueryFailure.knowledge();
        }
        var selected = new LinkedHashSet<Basis>();
        for (var ref : usage.knowledge()) {
            long binding = Ids.parse(ref.bindingId());
            if (!frozen.contains(binding)) {
                throw QueryFailure.knowledge();
            }
            var basis = recalled.stream()
                    .filter(item -> item.binding().id() == binding && item.ordinal() == ref.fragment())
                    .findFirst()
                    .orElseGet(() -> {
                        // 完全未召回时用原片段摘要定位，仍复用普通回读的完整权限和依赖核验。
                        var pinned = versions.requirePinnedForQuery(source, binding);
                        var fragment = verifiedChunks(pinned).stream()
                                .filter(chunk -> chunk.ordinal() == ref.fragment())
                                .findFirst()
                                .orElseThrow(QueryFailure::knowledge);
                        return basis(source, new Hit(ref.bindingId(), ref.fragment(), fragment.digest()));
                    });
            if (!Objects.equals(ref.buildId(), basis.binding().buildId())
                    || !Ids.text(basis.binding().documentRevisionId()).equals(ref.documentRevisionId())) {
                throw QueryFailure.knowledge();
            }
            selected.add(basis);
        }
        if (selected.size() > MAX_PLAN_EVIDENCE) {
            throw QueryFailure.resource();
        }
        selected.addAll(recalled);
        return List.copyOf(selected);
    }

    /**
     * 只读取实际召回的固定片段并提供该片段确切治理依据。
     */
    public Basis basis(long sourceId, Hit hit) {
        return bases(sourceId, List.of(hit)).get(0);
    }

    /**
     * 保留候选顺序。同一绑定的发布核对和目录读取只在本次组装内复用。
     */
    List<Basis> bases(long sourceId, List<Hit> hits) {
        return bases(sourceId, hits, null);
    }

    /**
     * 固定候选同样逐段核对所有物理引用，命中不等于获准使用。
     */
    List<Basis> bases(long sourceId, List<Hit> hits, PinnedEvidence trial) {
        var verified = new HashMap<Long, VerifiedPublication>();
        var result = new ArrayList<Basis>(hits.size());
        for (var hit : hits) {
            // 复用同一已核验绑定，每次重新召回或复核仍须读取当前权威状态。
            var published = verified.computeIfAbsent(Ids.parse(hit.binding()), binding -> {
                var pinned = trial != null && trial.binding().id() == binding
                        ? trial
                        : versions.readPinnedEvidenceForQuery(sourceId, binding);
                return new VerifiedPublication(pinned, publishedIndex.chunks(pinned.binding()), new HashMap<>());
            });
            result.add(basis(published, hit));
        }
        return result;
    }

    /**
     * 当前核对内的发布、片段清单和源对象，不跨模型调用保存。
     *
     * @param pinned 通过本次授权和发布控制的确切证据
     * @param chunks 此绑定的固定片段及摘要
     * @param directories 本次从同一目录上下文读取的对象
     */
    private record VerifiedPublication(
            PinnedEvidence pinned, List<Chunk> chunks, Map<Long, GovernanceCatalog.Entry> directories) {}

    /**
     * 以确切摘要和固定依赖范围组装单个片段供规划使用。
     */
    private Basis basis(VerifiedPublication published, Hit hit) {
        var pinned = published.pinned();
        var source = pinned.source();
        var chunk = published.chunks().stream()
                .filter(row -> row.ordinal() == hit.ordinal() && row.digest().equals(hit.digest()))
                .findFirst()
                .orElseThrow(QueryFailure::technical);
        var indexed = List.of(json.read(chunk.evidence(), Evidence[].class));
        var verifiedFacts = new ArrayList<Map.Entry<Reference, GovernanceFactVO>>();
        for (var evidence : indexed) {
            // 模型不能扩大索引和固定正文共同证明的范围。
            var verified = pinned.facts().entrySet().stream()
                    .filter(item -> {
                        var ref = item.getKey();
                        return Ids.text(ref.targetId()).equals(evidence.targetId())
                                && ref.kind().equals(evidence.kind())
                                && Ids.text(ref.objectId()).equals(evidence.objectId())
                                && ref.generation() == evidence.generation()
                                && Ids.text(ref.structureRevisionId()).equals(evidence.structureRevisionId())
                                && Ids.text(ref.factRevisionId()).equals(evidence.factRevisionId());
                    })
                    .findFirst()
                    .orElseThrow(QueryFailure::technical);
            verifiedFacts.add(verified);
        }
        var basis = assemble(source, pinned.binding(), chunk.ordinal(), chunk.body(), verifiedFacts, id -> published
                .directories()
                .computeIfAbsent(id, key -> catalog.current(source, key)));
        // 只携带经同一次已授权发布回读核实的指标名称，不扩大候选正文和可执行公式。
        var names = pinned.facts().values().stream()
                .filter(fact -> "METRIC".equals(fact.getTarget().getKind()))
                .map(GovernanceFactVO::getLabel)
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .sorted()
                .toList();
        return basis.withRetrieval(names, chunk.searchText());
    }

    /**
     * 候选验证与正式问数共用目录、已确认字段和治理事实的组装，仅正式问数带发布绑定。
     */
    static Basis assemble(
            Source source,
            Binding binding,
            int ordinal,
            String body,
            List<Map.Entry<Reference, GovernanceFactVO>> verifiedFacts,
            LongFunction<GovernanceCatalog.Entry> directory) {
        var tables = new LinkedHashMap<String, Table>();
        var indexedFields = new LinkedHashMap<String, Field>();
        var facts = new LinkedHashMap<String, GovernanceFactVO>();
        for (var verified : verifiedFacts) {
            // 每份依据都要与当前成功目录的稳定对象、世代和已确认修订相符。
            var ref = verified.getKey();
            var entry = directory.apply(ref.objectId());
            if (entry == null || entry.retired() || entry.generation() != ref.generation()) {
                throw QueryFailure.knowledge();
            }
            var fact = verified.getValue();
            if (!fact.getRevisionId().equals(Ids.text(ref.factRevisionId()))) {
                throw QueryFailure.knowledge();
            }
            facts.put(factKey(ref.kind(), Ids.text(ref.targetId())), fact);
            String name = entry.observation().structure().object().name();
            if ("TABLE".equals(ref.kind())) {
                // 同名不同模式必须有明确指代，首条链路按逻辑表名做唯一定位。
                if (tables.putIfAbsent(name, new Table(entry, new LinkedHashMap<>())) != null) {
                    throw QueryFailure.knowledge();
                }
            }
            if ("COLUMN".equals(ref.kind())) {
                var column = entry.column(ref.targetId());
                if (column == null) {
                    throw QueryFailure.knowledge();
                }
                indexedFields.put(Ids.text(ref.targetId()), new Field(name, column.name()));
            }
        }
        var labels = new LinkedHashMap<Field, String>();
        indexedFields.forEach((id, field) -> {
            var table = tables.get(field.table());
            if (table != null) {
                // 提供业务含义及源字段名，用于语义和输出权限核对。
                var fact = facts.get(factKey("COLUMN", id));
                String label = fact.getContent().path("meaning").asString(fact.getLabel());
                table.columns().put(field.column(), label);
                labels.put(field, label);
            }
        });
        return new Basis(source, binding, ordinal, body, tables, indexedFields, facts, labels);
    }

    /**
     * 已确认目录与当前片段允许引用的字段。
     */
    record Table(GovernanceCatalog.Entry entry, Map<String, String> columns) {}

    /**
     * 不同治理类型的数字目标可以重号，实际证据沿类型共同定位。
     */
    private static String factKey(String kind, String targetId) {
        return kind + ":" + targetId;
    }

    /**
     * 只在当前片段的已确认字段中读取可信目录列。
     */
    static Column confirmedColumn(Basis basis, Field field) {
        if (field == null || !basis.labels().containsKey(field)) {
            // 实际表有该列也不能替代当前片段对列的确认引用。
            return null;
        }
        var table = basis.tables().get(field.table());
        return table == null ? null : table.entry().named(field.column());
    }

    /**
     * 日期维度必须来自同版治理引用与原生 DATE 字段。
     */
    static boolean isDateField(Basis basis, Field field) {
        var column = confirmedColumn(basis, field);
        return column != null && "date".equalsIgnoreCase(column.nativeType());
    }

    /**
     * 普通表是当前编译器支持的物理连接对象。
     */
    static boolean ordinaryTable(Basis basis, String name) {
        return "TABLE"
                .equals(basis.tables()
                        .get(name)
                        .entry()
                        .observation()
                        .structure()
                        .object()
                        .type());
    }

    /**
     * 从已经绑定的严格计划提取辅助范围的物理列，不解析原问。
     */
    static List<Field> scopeFields(Plan plan) {
        var fields = new ArrayList<Field>();
        if (plan.grouping() != null) {
            // 分组字段与筛选字段均须有同版确切引用。
            fields.add(plan.grouping().field());
        }
        if (plan.filters() != null) {
            // 只读取 Python 绑定后的真实筛选列；参数值不参与候选选择。
            for (var filter : plan.filters()) {
                fields.add(filter == null ? null : filter.field());
            }
        }
        return fields;
    }

    /**
     * 仅补具名指标缺少的已绑定范围列。原片段必须独立证明公式及全部指标依赖。
     * 单份辅助片段须覆盖所有缺少的范围列和度量表，实际连接、权限及参数仍由编译器逐项验证。
     */
    static List<Basis> scopedBases(List<Basis> metrics, List<Basis> recalled, Plan plan) {
        var scope = scopeFields(plan);
        if (scope.isEmpty()
                || scope.contains(null)
                || plan.fields() == null
                || plan.fields().isEmpty()) {
            // 缺少明确物理范围或度量时不做组合。
            return List.of();
        }
        var result = new ArrayList<Basis>();
        for (var metric : metrics) {
            // 不允许借另一片段补造公式输入、固定条件或缺失的正式指标依赖。
            if (metric.binding() == null
                    || metric.composed()
                    || !metric.labels().keySet().containsAll(plan.fields())
                    || metric.facts().values().stream()
                            .noneMatch(fact -> "METRIC".equals(fact.getTarget().getKind())
                                    && fact.getLabel().equals(plan.metric())
                                    && fact.getDependencies() != null
                                    && fact.getDependencies().stream()
                                            .filter(ref -> "COLUMN".equals(ref.getKind()))
                                            .allMatch(ref -> metric.fields().containsKey(ref.getTargetId())))) {
                continue;
            }
            var missing = scope.stream()
                    .filter(field -> confirmedColumn(metric, field) == null)
                    .distinct()
                    .toList();
            if (missing.isEmpty()) {
                // 原证据已经完整时不扩张候选，仍由编译器检查其真实关联。
                continue;
            }
            for (var dimension : recalled) {
                // 同一次授权回读共用固定发布和目录实例。不得跨版本、跨来源或递归扩展。
                if (metric.binding() != dimension.binding()
                        || metric.source() != dimension.source()
                        || dimension.composed()
                        || metric.ordinal() == dimension.ordinal()
                        || missing.stream().anyMatch(field -> confirmedColumn(dimension, field) == null)
                        || !dimension.tables().containsKey(plan.fields().get(0).table())
                        || dimension.tables().entrySet().stream()
                                .anyMatch(entry -> metric.tables().containsKey(entry.getKey())
                                        && metric.tables().get(entry.getKey()).entry()
                                                != entry.getValue().entry())) {
                    continue;
                }
                result.add(withDimension(metric, dimension));
            }
        }
        return result;
    }

    /**
     * 表和列来自同一次固定修订核对，维度片段的其他指标及其固定条件不能替换原指标。
     */
    private static Basis withDimension(Basis metric, Basis dimension) {
        var tables = new LinkedHashMap<>(metric.tables());
        dimension
                .tables()
                .forEach((name, table) -> tables.merge(name, table, (left, right) -> {
                    // 合并同一目录对象上的确认列，不修改原候选。
                    var columns = new LinkedHashMap<>(left.columns());
                    columns.putAll(right.columns());
                    return new Table(left.entry(), columns);
                }));
        var facts = new LinkedHashMap<>(metric.facts());
        dimension.facts().forEach((key, fact) -> {
            // 治理事实在本次发布内按类型及稳定编号唯一定位。
            if (!"METRIC".equals(fact.getTarget().getKind())) {
                facts.putIfAbsent(key, fact);
            }
        });
        var fields = new LinkedHashMap<>(metric.fields());
        fields.putAll(dimension.fields());
        var labels = new LinkedHashMap<>(metric.labels());
        labels.putAll(dimension.labels());
        return new Basis(
                metric.source(),
                metric.binding(),
                metric.ordinal(),
                metric.text() + "\n同版范围依据（仅用于筛选、分组和关联）\n" + dimension.text(),
                tables,
                fields,
                facts,
                labels,
                dimension.ordinal(),
                metric.publishedMetricNames(),
                null);
    }

    /**
     * Java 唯一可信的片段结构，模型不能回填 SQL 标识。
     * 组合时 ordinal 仍标识指标正文，dimensionOrdinal 标识提供筛选、分组与关联的同版片段。
     */
    record Basis(
            Source source,
            Binding binding,
            int ordinal,
            String text,
            Map<String, Table> tables,
            Map<String, Field> fields,
            Map<String, GovernanceFactVO> facts,
            Map<Field, String> labels,
            Integer dimensionOrdinal,
            List<String> publishedMetricNames,
            String searchText) {

        /**
         * 组合片段的旧形状以及测试构造不携带完整发布名称索引。
         */
        Basis(
                Source source,
                Binding binding,
                int ordinal,
                String text,
                Map<String, Table> tables,
                Map<String, Field> fields,
                Map<String, GovernanceFactVO> facts,
                Map<Field, String> labels,
                Integer dimensionOrdinal) {
            this(source, binding, ordinal, text, tables, fields, facts, labels, dimensionOrdinal, List.of(), null);
        }

        /**
         * 普通发布片段和候选验证均只有一份来源。
         */
        Basis(
                Source source,
                Binding binding,
                int ordinal,
                String text,
                Map<String, Table> tables,
                Map<String, Field> fields,
                Map<String, GovernanceFactVO> facts,
                Map<Field, String> labels) {
            this(source, binding, ordinal, text, tables, fields, facts, labels, null);
        }

        /**
         * 仅在该片段的确切治理引用全部通过后附带当时的召回文本。
         */
        Basis withRetrieval(List<String> names, String search) {
            return new Basis(
                    source,
                    binding,
                    ordinal,
                    text,
                    tables,
                    fields,
                    facts,
                    labels,
                    dimensionOrdinal,
                    List.copyOf(names),
                    search);
        }

        /**
         * 原有代次按原正文重排。检索文本不能进入纯知识交付路径。
         */
        String rankingText() {
            return searchText == null ? text : searchText;
        }

        /**
         * 是否有另一份分组依据。零是合法的片段序号，不能用作缺省值。
         */
        boolean composed() {
            return dimensionOrdinal != null;
        }

        /**
         * 同一片段上读取某类稳定目标的确切治理修订。
         */
        GovernanceFactVO fact(String kind, long targetId) {
            return facts.get(factKey(kind, Ids.text(targetId)));
        }

        /**
         * 模型上下文仅含已授权确认内容及逻辑表列。
         */
        static QueryEvidenceSnippetDTO evidenceSnippet(Basis basis, Integer version) {
            var result = basis.snippet();
            if (QueryProtocol.structured(version)) {
                result.setSemantic(SemanticCatalog.from(basis.facts().values()));
                if (!basis.composed()) {
                    result.setSection(basis.ordinal());
                }
            }
            if (Integer.valueOf(4).equals(version)
                    || Integer.valueOf(5).equals(version)
                    || Integer.valueOf(6).equals(version)
                    || QueryProtocol.unified(version)) {
                // 旧节点输入不得增加字段，以便使用原检查点指纹恢复。
                result.setPublishedMetricNames(basis.publishedMetricNames());
            }
            return result;
        }

        /**
         * 仅提供逻辑表列与当前已确认的事实。
         */
        QueryEvidenceSnippetDTO snippet() {
            var columns = new LinkedHashMap<String, Map<String, String>>();
            tables.forEach((name, table) -> {
                var typed = new LinkedHashMap<String, String>();
                table.columns().forEach((column, label) -> {
                    // 编码与外键含义可能相似，规划时仍需要知道实际绑定类型。
                    var physical = table.entry().named(column);
                    var fact = fact("COLUMN", physical.columnId());
                    var businessName = fact == null
                            ? ""
                            : fact.getContent()
                                    .path("businessName")
                                    .asString("")
                                    .strip();
                    // 规划和复核直接看到已确认的业务名，避免把名称列和上级分类混同。
                    typed.put(
                            column,
                            (businessName.isBlank() || businessName.equals(label) ? "" : businessName + " · ") + label
                                    + "（字段类型 " + physical.nativeType() + "）");
                });
                columns.put(name, typed);
            });
            var metrics = facts.values().stream()
                    .filter(fact -> "METRIC".equals(fact.getTarget().getKind()))
                    .map(fact -> new Metric(
                            fact.getLabel(),
                            fact.getContent().path("meaning").asString(),
                            fact.getContent().path("rule").asString(),
                            fact.getContent().path("usage").asString(),
                            confirmedMetricRules(fact)))
                    .toList();
            return new QueryEvidenceSnippetDTO(Ids.text(binding.id()), text, columns, metrics);
        }

        /**
         * 把已确认的列标识换成受控的逻辑表列，让两个模型节点可直接核对计划。
         */
        private ConfirmedMetricRules confirmedMetricRules(GovernanceFactVO fact) {
            var rules = QuerySql.confirmedMetricRules(this, fact);
            if (rules == null) {
                // 证据不全时保留原指标正文，由编译器拒绝该执行口径。
                return null;
            }
            // 提供同版物理表达式和确切有序字段，Python 负责选定并绑定。
            var formula = MetricFormula.parse(fact.getContent().path("rule").asString());
            return new ConfirmedMetricRules(
                    rules.getDateMode(),
                    "BUSINESS_DAY".equals(rules.getDateMode()) ? fields.get(rules.getDateFieldId()) : null,
                    rules.getFixedFilters().stream()
                            .map(filter -> new Condition(fields.get(filter.getFieldId()), filter.getValue()))
                            .toList(),
                    rules.getUnitMode(),
                    rules.getUnit(),
                    "COLUMN".equals(rules.getUnitMode()) ? fields.get(rules.getUnitFieldId()) : null,
                    rules.getRequiredFilterFieldIds() == null
                            ? List.of()
                            : rules.getRequiredFilterFieldIds().stream()
                                    .map(fields::get)
                                    .toList(),
                    formula != null ? formula.operation() : null,
                    formula != null ? QuerySql.confirmedMetricFields(this, fact, formula) : List.of());
        }

        /**
         * 页面仅展示正式依据身份，不外发完整正文或索引字段。
         */
        QueryEvidenceVO evidence() {
            return new QueryEvidenceVO(
                    binding.title(), binding.revision(), Ids.text(binding.documentRevisionId()), ordinal);
        }
    }
}
