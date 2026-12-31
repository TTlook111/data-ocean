package com.dataocean.module.governance.service.impl;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.Ids;
import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.common.security.UserContext;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.entity.dto.AuditWriteDTO;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceNotes;
import com.dataocean.module.datasource.service.GovernanceNotes.Note;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.governance.entity.dto.GovernanceCandidateDraftDTO;
import com.dataocean.module.governance.entity.dto.GovernanceCandidateReviewDTO;
import com.dataocean.module.governance.entity.dto.GovernanceTargetDTO;
import com.dataocean.module.governance.entity.po.GovernanceGenerationPO;
import com.dataocean.module.governance.entity.vo.GovernanceCandidateVO;
import com.dataocean.module.governance.entity.vo.GovernanceCandidateVO.Definition;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.mapper.GovernanceDiscoveryMapper;
import com.dataocean.module.governance.mapper.GovernanceDiscoveryMapper.Candidate;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.DefinitionReview.JoinEndpoint;
import com.dataocean.module.governance.service.DefinitionReview.JoinKey;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Basis;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Field;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.MetricCheck;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.MetricDefinition;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.NoteRef;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Pair;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Proposal;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Scope;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.StructureRef;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Table;
import com.dataocean.module.governance.service.GovernanceGenerationWire.Evidence;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.governance.service.MetricFormula;
import com.dataocean.module.governance.service.MetricRules;
import com.dataocean.module.governance.service.RelationWindows;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.model.service.ModelRegistry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * 将模型候选绑定到同源目录和确切资料，保存可回看的人工审核。
 */
@Service
@RequiredArgsConstructor
public class GovernanceDiscovery {

    /**
     * 正式判重逐页读取，每批只向 Python 发送有权读取的当前定义。
     */
    private static final int METRIC_REVIEW_PAGE_SIZE = 40;

    /**
     * 平台候选及版本操作。
     */
    private final GovernanceDiscoveryMapper candidates;

    /**
     * 来源快照、对象归属与当前事实。
     */
    private final GovernanceCatalog catalog;

    /**
     * 已确认的表和列定义版本。
     */
    private final GovernanceEntries entries;

    /**
     * 只读取当前可用的列确认修订，排除待补、已禁止及失效的业务名称。
     */
    private final GovernanceQueries queries;

    /**
     * 确切业务资料修订。
     */
    private final GovernanceNotes notes;

    /**
     * 继续使用既有的操作授权。
     */
    private final PermissionService permissions;

    /**
     * 对明确内部结构序列化。
     */
    private final JsonCodec json;

    /**
     * 人工创建使用共用的命令防重和提交回执。
     */
    private final MutationService commands;

    /**
     * 在创建事务内记录操作和稳定候选身份。
     */
    private final AuditService audit;

    /**
     * 候选实际使用的样本字段回执。
     */
    private final GovernanceSampleMapper sampleAttempts;

    /**
     * 查看和审核时重新检查实际样本的权限。
     */
    private final GovernanceSampleAccess sampleAccess;

    /**
     * 只按 Python 返回的引用核验依赖。
     */
    private final DefinitionReview review;

    /**
     * 将外部类型转换为已接入的实际业务节点。
     */
    public String node(String kind) {
        return switch (kind) {
                // 两类任务分别绑定各自的配置修订。
            case "RELATION" -> ModelRegistry.RELATION_DISCOVERY;
            case "METRIC" -> ModelRegistry.METRIC_DISCOVERY;
            default -> throw BizIllegalException.invalid("请选择关联或指标");
        };
    }

    /**
     * 使用源锁所确认的目录组装这次可见的结构和验证查找表。
     */
    public DiscoveryInput input(Source source, Entry anchor, String kind) {
        var peers = new ArrayList<Entry>();
        peers.add(anchor);
        peers.addAll(catalog.peers(source, anchor.id(), 23));
        var byName = new LinkedHashMap<String, Entry>();
        var refs = new LinkedHashMap<String, StructureRef>();
        for (Entry entry : peers) {
            // 含 Schema 的同名表只允许按确切路径查找。
            var object = entry.observation().structure().object();
            byName.put(qualified(entry), entry);
            if (object.catalog() != null && !object.catalog().isBlank()) {
                byName.put(object.catalog() + "." + qualified(entry), entry);
            }
            for (var column : entry.columns().stream().limit(48).toList()) {
                // 固定模型能引用的稳定字段及当次修订。
                var id = Long.toString(column.columnId());
                refs.put(
                        id,
                        new StructureRef(
                                Long.toString(entry.id()),
                                Ids.text(entry.observation().revisionId()),
                                id,
                                Long.toString(column.revisionId()),
                                qualified(entry) + "." + column.name(),
                                column.nativeType()));
            }
        }
        var tables = new ArrayList<Table>();
        for (Entry entry : peers) {
            // 外键必须在同一成功范围内逐对定位完整成员。
            var structure = entry.observation().structure();
            var primary = structure.primaryKeys().stream().map(Key::field).collect(Collectors.toSet());
            var fields = entry.columns().stream()
                    .limit(48)
                    .map(column -> new Field(
                            Long.toString(column.columnId()),
                            column.name(),
                            column.nativeType(),
                            column.sourceComment(),
                            primary.contains(column.name())))
                    .toList();
            var keys = new ArrayList<List<Pair>>();
            for (var group : Key.groups(structure.foreignKeys())) {
                // 缺位或重号时不能将残缺的键或多组匿名键当作一条完整关联。
                if (!completeKey(group)) {
                    continue;
                }
                // 以采集键内的顺序产生完整配对。
                var pairs = group.stream()
                        .map(key -> {
                            // 源外目标或缺少任一成员时，这个键不进入发现范围。
                            var target = byName.get(key.referencedObject());
                            var left = entry.named(key.field());
                            var right = target == null ? null : target.named(key.referencedField());
                            return left == null || right == null
                                    ? null
                                    : new Pair(Long.toString(left.columnId()), Long.toString(right.columnId()));
                        })
                        .toList();
                if (pairs.stream()
                        .allMatch(pair ->
                                pair != null && refs.containsKey(pair.left()) && refs.containsKey(pair.right()))) {
                    // 只提供可核实的完整外键，而不是同名线索。
                    keys.add(pairs);
                }
            }
            tables.add(new Table(Long.toString(entry.id()), qualified(entry), fields, keys));
        }
        return new DiscoveryInput(new Scope(kind, Long.toString(anchor.id()), tables, List.of()), refs);
    }

    /**
     * 已按键内序号排序的外键必须从一开始连续，且所有成员指向同一目标。
     */
    private boolean completeKey(List<Key> group) {
        String target = group.get(0).referencedObject();
        for (int i = 0; i < group.size(); i++) {
            // 仅检查驱动回报的结构身份，不根据列名推断缺失成员。
            var key = group.get(i);
            if (key.ordinal() != i + 1 || target == null || !target.equals(key.referencedObject())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 仅为模型输入补充已确认、仍可用且可见的指标；回执核对无须重复读取该批定义。
     */
    public Scope promptScope(Source source, Entry anchor, String kind) {
        var input = input(source, anchor, kind);
        var scope = input.scope();
        if (!"METRIC".equals(kind)) {
            return scope;
        }
        // 给 Python 提供有界正式指标，查询不统计总量，也不让未确认候选占用输入空间。
        var existing = new ArrayList<Definition>();
        var contexts = new LinkedHashMap<GovernanceTarget, GovernanceEntries.Context>();
        for (var row : candidates
                .list(new Page<>(1, 40, false), source.id(), anchor.id(), kind, "CONFIRMED")
                .getRecords()) {
            // 同批指标可能共用表和列的确认依据，复用当前目录视图。
            var current =
                    view(row, source, target -> contexts.computeIfAbsent(target, key -> entries.get(source, key)));
            var definition = current.getDefinition();
            if ("CONFIRMED".equals(current.getState())
                    && definition != null
                    && input.refs().keySet().containsAll(definition.getFields())) {
                existing.add(definition);
            }
        }
        return new Scope(kind, scope.anchor(), scope.tables(), existing);
    }

    /**
     * 校验完整结果后持久化可审查的候选，重复发现不会改写旧记录。
     */
    public void finish(
            GovernanceGenerationPO task,
            Source source,
            DiscoveryInput input,
            List<Note> notes,
            List<Proposal> proposals) {
        if (proposals == null || proposals.size() > 6) {
            // 仅处理明确有限的发现结果。
            throw BizIllegalException.invalid("模型返回的候选格式不正确");
        }
        var prepared = new ArrayList<Prepared>();
        for (Proposal proposal : proposals) {
            // 写入前完成所有业务验证。
            var value = prepare(input, notes, proposal);
            if (value != null) {
                prepared.add(value);
            }
        }
        boolean metric = "METRIC".equals(task.getDiscoveryKind());
        var checks = metric && !prepared.isEmpty()
                ? metricChecks(source, task.getObjectId(), prepared)
                : List.<MetricCheck>of();
        for (int index = 0; index < prepared.size(); index++) {
            var value = prepared.get(index);
            var check = metric ? checks.get(index) : null;
            if (check == MetricCheck.DUPLICATE) {
                // Python 已核实当前正式口径，直接保留其已有审核记录。
                continue;
            }
            var basis = check == null
                    ? value.basis()
                    : new Basis(
                            value.basis().structures(),
                            value.basis().notes(),
                            value.basis().foreignKey(),
                            check);
            // 精确提交内容与固定依据构成原有持久化幂等键，业务口径已经由 Python 核对。
            var content = new ArrayList<Object>(List.of(
                    value.definition().getPairs(),
                    value.definition().getFields(),
                    value.definition().getMeaning(),
                    value.definition().getRule(),
                    value.definition().getUsage()));
            if (value.definition().getMetricRules() != null) {
                // 结构化条件变化属于不同的提交内容。
                content.add(value.definition().getMetricRules());
            }
            if (value.definition().getRelationWindow() != null) {
                // 同一组关联键可能在不同日期适用，候选身份必须包含窗口。
                content.add(value.definition().getRelationWindow());
            }
            String contentKey = digest(json.write(content));
            String identity = identity(contentKey, basis, notes);
            if (alreadyRecorded(task, contentKey, identity, basis, notes)) {
                // 同一有效依据继续沿用原有草稿与审核。
                continue;
            }
            long id = IdWorker.getId();
            candidates.add(
                    id,
                    task.getRequestId(),
                    task.getSourceId(),
                    task.getObjectId(),
                    task.getDiscoveryKind(),
                    identity,
                    task.getSnapshotId(),
                    json.write(basis));
            basis.structures().stream()
                    .map(StructureRef::objectId)
                    .distinct()
                    .forEach(object -> candidates.attach(id, Ids.parse(object)));
            candidates.revise(
                    IdWorker.getId(),
                    id,
                    1,
                    "CANDIDATE",
                    json.write(value.definition()),
                    "[]",
                    task.getRequestedBy(),
                    null);
        }
    }

    /**
     * 源锁事务内完整读取同一适用对象的确认定义。平台只负责授权、版本及分页，累积业务决定由 Python 完成。
     */
    private List<MetricCheck> metricChecks(Source source, long object, List<Prepared> prepared) {
        var proposals = prepared.stream()
                .map(value -> metricDefinition(value.definition(), value.basis()))
                .toList();
        List<MetricCheck> decisions = List.of();
        var read = entries.reader(source);
        for (long page = 1; ; page++) {
            // 同一源锁保护当前确认指针，完整翻页不受模型参考样本及提示预算影响。
            var rows = candidates
                    .list(new Page<>(page, METRIC_REVIEW_PAGE_SIZE, false), source.id(), object, "METRIC", "CONFIRMED")
                    .getRecords();
            var confirmed = new ArrayList<MetricDefinition>();
            boolean complete = true;
            for (var row : rows) {
                // 封装现行确认有效性及发起人权限，失效项不参与判重，受限正文不进入 Python。
                var current = view(row, source, read);
                if (!"CONFIRMED".equals(current.getState())) {
                    continue;
                }
                if (current.getDefinition() == null) {
                    complete = false;
                } else {
                    confirmed.add(metricDefinition(current.getDefinition(), current.getBasis()));
                }
            }
            try {
                decisions = review.compareMetrics(
                                new DefinitionReview.MetricReview(proposals, confirmed, decisions, complete))
                        .decisions();
            } catch (BizIllegalException unavailable) {
                // 核验服务不可用时保留已证实的重复，其余候选标记待核实，不能宣称已核全。
                var pending = new ArrayList<MetricCheck>();
                for (int index = 0; index < proposals.size(); index++) {
                    pending.add(
                            !decisions.isEmpty() && decisions.get(index) == MetricCheck.DUPLICATE
                                    ? MetricCheck.DUPLICATE
                                    : MetricCheck.UNVERIFIED);
                }
                return pending;
            }
            if (rows.size() < METRIC_REVIEW_PAGE_SIZE
                    || decisions.stream().allMatch(check -> check == MetricCheck.DUPLICATE)) {
                // 只有完整读取范围或每项均已证实重复才结束。
                return decisions;
            }
        }
    }

    /**
     * 判重不向 Python 传递人工说明、资料正文或任何连接信息。
     */
    private MetricDefinition metricDefinition(Definition definition, Basis basis) {
        return new MetricDefinition(
                definition.getRule(), definition.getFields(), definition.getMetricRules(), basis.structures());
    }

    /**
     * 依据身份固定结构修订和所引资料的实质内容，标题变化不会产生重复候选。
     */
    private String identity(String contentKey, Basis basis, List<Note> inputs) {
        var referencedIds = basis.notes().stream().map(NoteRef::noteId).collect(Collectors.toSet());
        var documents = inputs.stream()
                .filter(note -> referencedIds.contains(Long.toString(note.noteId())))
                .sorted(Comparator.comparingLong(Note::noteId))
                .map(note -> List.of(
                        note.noteId(),
                        note.body(),
                        note.files().stream()
                                .map(GovernanceNotes.File::digest)
                                .sorted()
                                .toList()))
                .toList();
        return digest(json.write(List.of(contentKey, basis.structures(), basis.foreignKey(), documents)));
    }

    /**
     * 兼容旧版精确内容键，防止相同内容及固定依据被重复持久化。
     */
    private boolean alreadyRecorded(
            GovernanceGenerationPO task, String contentKey, String identity, Basis current, List<Note> inputs) {
        long source = task.getSourceId();
        String kind = task.getDiscoveryKind();
        if (candidates.evidenceForIdentity(source, kind, identity) != null) {
            // 已按完整依据去重。
            return true;
        }
        String evidence = candidates.evidenceForIdentity(source, kind, contentKey);
        if (evidence == null) {
            // 没有需核对固定依据的旧提交记录。
            return false;
        }
        Basis previous = json.read(evidence, Basis.class);
        var before = previous.notes().stream().map(NoteRef::noteId).collect(Collectors.toSet());
        var after = current.notes().stream().map(NoteRef::noteId).collect(Collectors.toSet());
        return previous.structures().equals(current.structures())
                && previous.foreignKey() == current.foreignKey()
                && before.equals(after)
                && previous.notes().stream().distinct().allMatch(ref -> {
                    // 从固定历史修订读取正文，标题不同仍可复用。
                    var old = notes.revision(source, Ids.parse(ref.noteId()), Ids.parse(ref.revisionId()));
                    return inputs.stream().anyMatch(note -> note.noteId() == old.noteId() && note.equivalent(old));
                });
    }

    /**
     * 以实际同源对象分页读取候选。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageVO<GovernanceCandidateVO> list(long source, long object, String kind, PageQuery page) {
        node(kind);
        var origin = catalog.source(source, false);
        return PageVO.from(
                candidates.list(page.toFixedOrderMpPage(), source, object, kind, null), row -> view(row, origin));
    }

    /**
     * 反馈修订弹窗只回读当前绑定的候选，沿用列表相同的证据可见性。
     */
    @Transactional(readOnly = true)
    public GovernanceCandidateVO detail(long source, long object, long id) {
        var origin = catalog.source(source, false);
        var candidate = candidates.readForObject(source, object, id);
        if (candidate == null) {
            throw BizIllegalException.missing();
        }
        return view(candidate, origin);
    }

    /**
     * 人工新增独立于模型任务，首次提交同时固定来源、初始修订和审计。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MutationVO create(long source, long object, String kind, String command, GovernanceCandidateDraftDTO input) {
        node(kind);
        if ("REJECT".equals(input.getAction())) {
            throw BizIllegalException.invalid("新增候选只能保存或确认");
        }
        return commands.execute(
                "governance.edit",
                command,
                "governance-candidate:" + source + "/" + object + "/" + kind,
                input,
                null,
                false,
                false,
                () -> createLocked(source, object, kind, command, input));
    }

    /**
     * 按当前成功目录保存人工内容；只填了部分定义时允许先提交草稿。
     */
    private MutationVO createLocked(
            long source, long object, String kind, String command, GovernanceCandidateDraftDTO input) {
        var origin = catalog.source(source, true);
        var anchor = entries.get(origin, GovernanceTarget.table(source, object));
        if (!"AVAILABLE".equals(anchor.availability())) {
            throw BizIllegalException.state("当前来源状态不允许新增治理定义");
        }
        var empty = new Definition("", "", "", "", List.of(), List.of(), false, null, null);
        var prepared = edited(origin, object, kind, empty, new Basis(List.of(), List.of(), false), input);
        var definition = prepared.definition();
        var basis = prepared.basis();
        if (definition.equals(empty)) {
            throw BizIllegalException.invalid("请填写治理内容或选择依赖字段");
        }
        boolean confirm = "CONFIRM".equals(input.getAction());
        List<Dependency> dependencies = List.of();
        if (confirm) {
            permissions.require("governance.confirm");
            dependencies = confirmDefinition(origin, kind, definition, basis, true);
        }
        long id = IdWorker.getId();
        String target = Long.toString(id);
        String evidence = json.write(basis);
        candidates.add(id, null, source, object, kind, digest("manual:" + id), origin.snapshotId(), evidence);
        // 不完整的人工草稿仍归当前表，选定依赖后也能从实际涉及的表找到。
        candidates.attach(id, object);
        basis.structures().stream()
                .map(StructureRef::objectId)
                .distinct()
                .map(Ids::parse)
                .filter(related -> related != object)
                .forEach(related -> candidates.attach(id, related));
        candidates.revise(
                IdWorker.getId(),
                id,
                1,
                confirm ? "CONFIRMED" : "DRAFT",
                json.write(definition),
                json.write(dependencies),
                UserContext.getUser(),
                evidence);
        audit.record(AuditWriteDTO.builder()
                .actionCode("governance.edit")
                .targetType("governance_candidate")
                .targetId(target)
                .targetName(definition.getName().isBlank() ? kind : definition.getName())
                .securityVersion(commands.auditSecurityVersion(false))
                .commandId(UUID.fromString(command).toString())
                .build());
        return new MutationVO(command, "governance_candidate", target, 1);
    }

    /**
     * 以当前候选版本保存人工内容，并在确认时固定已审核的依赖。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public GovernanceCandidateVO review(long source, long object, long id, GovernanceCandidateReviewDTO input) {
        var origin = catalog.source(source, true);
        var row = candidates.lock(source, object, id);
        if (row == null) {
            // 非当前同源表的候选不可办理。
            throw BizIllegalException.missing();
        }
        if (row.version() != input.getVersion()) {
            // 并行编辑采用当前版本比较。
            throw BizIllegalException.conflict();
        }
        var original = json.read(row.evidence(), Basis.class);
        if (row.usedBusinessNotes() || !original.notes().isEmpty()) {
            // 模型漏标引用时，仍按实际发送的资料核对工作人员资格。
            permissions.require("business-notes.view");
        }
        if (!canViewSamples(row)) {
            // 样本使用资格撤回后也不能从审核入口取得候选内容。
            throw BizIllegalException.denied();
        }
        var before = json.read(row.content(), Definition.class);
        boolean reject = "REJECT".equals(input.getAction());
        boolean confirm = "CONFIRM".equals(input.getAction());
        if (reject && !"RELATION".equals(row.kind())) {
            // 拒绝表示关系审核结论，仅适用于关系候选。
            throw BizIllegalException.invalid("只有关联候选可以拒绝");
        }
        var updated =
                reject ? new Prepared(before, original) : edited(origin, object, row.kind(), before, original, input);
        var definition = updated.definition();
        var basis = updated.basis();
        if (!reject && (!confirm || !before.equals(definition) || !original.equals(basis))) {
            // 只拥有审核权限的人可确认已经保存的内容。
            permissions.require("governance.edit");
        }
        List<Dependency> dependencies = List.of();
        if (confirm || reject) {
            // 核验人真正提交审核时，才记载确认及实际依赖。
            permissions.require("governance.confirm");
        }
        if (confirm) {
            dependencies = confirmDefinition(origin, row.kind(), definition, basis, row.requestId() == null);
        }
        String state = reject ? "REJECTED" : confirm ? "CONFIRMED" : "DRAFT";
        String content = json.write(definition);
        String versions = json.write(dependencies);
        String evidence = json.write(basis);
        candidates.revise(
                IdWorker.getId(), id, row.version() + 1, state, content, versions, UserContext.getUser(), evidence);
        if (!original.structures().equals(basis.structures())) {
            // 当前两端入口指向新依赖，历史修订继续保留原结构。
            candidates.detachObjects(id);
            basis.structures().stream()
                    .map(StructureRef::objectId)
                    .distinct()
                    .forEach(target -> candidates.attach(id, Ids.parse(target)));
        }
        if (candidates.promote(id, row.version()) != 1) {
            // 指针推进失败时本次新修订回滚。
            throw BizIllegalException.conflict();
        }
        return view(
                new Candidate(
                        id,
                        row.requestId(),
                        source,
                        row.objectId(),
                        row.kind(),
                        row.snapshotId(),
                        evidence,
                        row.version() + 1,
                        state,
                        content,
                        versions,
                        row.usedBusinessNotes(),
                        row.usedSamples()),
                origin);
    }

    /**
     * 审核复用业务字段、实际引用和依赖确认校验。
     */
    private List<Dependency> confirmDefinition(
            Source origin, String kind, Definition definition, Basis basis, boolean manual) {
        if (definition.getName().isBlank()
                || definition.getMeaning().isBlank()
                || definition.getRule().isBlank()) {
            throw BizIllegalException.invalid("请填写业务名称、含义和完整规则，再确认治理");
        }
        if (definition.isDefaultMetric() && definition.getUsage().isBlank()) {
            throw BizIllegalException.invalid("请填写默认口径的适用条件");
        }
        if (manual && basis.structures().isEmpty()) {
            // 部分草稿允许没有依赖，正式确认至少需要当前对象的实际字段。
            throw BizIllegalException.invalid("请为当前治理对象选择依赖字段");
        }
        if ("METRIC".equals(kind)) {
            // 计算公式及独立的固定筛选均须能用已选目录字段执行。
            var reviewed = references(definition, basis.structures(), List.of());
            var formula = MetricFormula.parse(definition.getRule());
            if (formula == null) {
                throw BizIllegalException.invalid("请填写使用已选依赖的纯计算公式。固定条件请在固定筛选中填写");
            }
            if (!reviewed.allowed()) {
                // 计算树与普通公式均须通过同一业务复核。
                throw BizIllegalException.invalid("请核对指标公式、计量单位及筛选范围，消除说明与执行规则的冲突");
            }
            // 只有实际选中的依赖字段才可定义业务日、固定筛选或币种约束。
            var types =
                    basis.structures().stream().collect(Collectors.toMap(StructureRef::fieldId, StructureRef::type));
            if (!MetricRules.complete(definition.getMetricRules(), types::get)) {
                throw BizIllegalException.invalid("请确认指标的业务日期、固定筛选和计量单位，并选入对应依赖字段");
            }
            // 公式列与规则列都必须来自同一批已选依赖。
            var ids = formula.bind(basis.structures(), StructureRef::label, StructureRef::fieldId);
            if (!MetricRules.validOperands(formula, definition.getMetricRules(), ids, types::get)) {
                throw BizIllegalException.invalid("请核对公式字段和类型。复合量须指定固定单位，条件占比用 %，分子条件不可再作全局筛选");
            }
            return dependencies(origin, basis, target -> entries.get(origin, target));
        }
        // 先核对原依赖的确认和结构修订，再从同一次读取中按字段身份定位两端。
        var columns = new LinkedHashMap<String, GovernanceEntries.Context>();
        var confirmed = dependencies(origin, basis, target -> {
            // 额外依赖与两个关联端点共用一份核验结果，不能按字段顺序取前两列。
            var context = entries.get(origin, target);
            if (target.isColumn()) {
                // 稳定列编号只在当前来源的完整依赖内使用。
                columns.put(Ids.text(target.target()), context);
            }
            return context;
        });
        List<JoinKey> keys = List.of();
        if (definition.getPairs().size() == 1) {
            // 复合关联不能拆成独立的主外键证明。
            var pair = definition.getPairs().get(0);
            keys = DefinitionReview.joinKeys(endpoint(columns.get(pair.left())), endpoint(columns.get(pair.right())));
        }
        var reviewed = references(definition, basis.structures(), keys);
        if (definition.getRelationWindow() == null
                || RelationWindows.bounds(definition.getRelationWindow()) == null
                || !reviewed.allowed()) {
            // 有额外条件或日期待核实时，保留草稿供治理人员处理。
            throw BizIllegalException.invalid("请核实关联适用条件。日期限制须填写有效适用期，其他筛选条件暂不能确认");
        }
        return confirmed;
    }

    /**
     * 只交付同一确认版本的名称和目录证据，历史候选保存的外键标记不能代替当前结构。
     */
    private JoinEndpoint endpoint(GovernanceEntries.Context context) {
        if (context == null) {
            // 缺少任一端点时不拼凑证据。
            return null;
        }
        var revision = queries.confirmedForKnowledge(context, false);
        if (revision == null
                || !Objects.equals(revision.getId(), context.item().getHeadRevisionId())
                || !Objects.equals(revision.getColumnRevisionId(), context.columnRevision())) {
            // 未决变更或不同列修订均不能替代当前确认。
            return null;
        }
        var name = json.mapper()
                .readTree(revision.getContent())
                .path("businessName")
                .asString("");
        return new JoinEndpoint(
                context.entry().observation().structure(), context.field().name(), name);
    }

    /**
     * 保存前将人工修改的依赖解析为当前同源目录及确切结构版本。
     */
    private Prepared edited(
            Source source,
            long anchor,
            String kind,
            Definition before,
            Basis original,
            GovernanceCandidateDraftDTO input) {
        boolean relation = "RELATION".equals(kind);
        boolean defaultMetric = input.getDefaultMetric() == null ? before.isDefaultMetric() : input.getDefaultMetric();
        if (relation && (defaultMetric || input.getMetricRules() != null)
                || !relation
                        && (input.getRelationWindow() != null
                                || input.getPairs() != null && !input.getPairs().isEmpty())) {
            // 关联和指标只接受各自的专属定义。
            throw BizIllegalException.invalid("所选定义与当前治理类型不符");
        }
        var pairs = before.getPairs();
        var basis = original;
        if (input.getFields() != null || input.getPairs() != null) {
            var refs = new LinkedHashMap<String, StructureRef>();
            var oldPairs = before.getPairs().stream()
                    .flatMap(pair -> Stream.of(pair.left(), pair.right()))
                    .collect(Collectors.toSet());
            if (input.getFields() == null) {
                // 未提交替换时保留旧用途和筛选字段，旧连接字段由当前字段对提供。
                original.structures().stream()
                        .filter(ref -> input.getPairs() == null || !oldPairs.contains(ref.fieldId()))
                        .map(ref -> structure(source, ref.objectId(), ref.fieldId()))
                        .forEach(ref -> refs.put(ref.fieldId(), ref));
            } else {
                // 显式选择的范围按稳定对象和字段身份重读。
                input.getFields().stream()
                        .map(target -> structure(source, target))
                        .forEach(ref -> refs.put(ref.fieldId(), ref));
            }
            if (input.getPairs() != null) {
                // 修改完整连接键后，原字段对留在历史定义。
                pairs = input.getPairs().stream()
                        .map(pair -> {
                            var left = structure(source, pair.getLeft());
                            var right = structure(source, pair.getRight());
                            refs.put(left.fieldId(), left);
                            refs.put(right.fieldId(), right);
                            return new Pair(left.fieldId(), right.fieldId());
                        })
                        .toList();
            } else {
                // 只修改筛选字段时仍保留现有关系键。
                original.structures().stream()
                        .filter(ref -> oldPairs.contains(ref.fieldId()))
                        .map(ref -> structure(source, ref.objectId(), ref.fieldId()))
                        .forEach(ref -> refs.put(ref.fieldId(), ref));
            }
            var structures = List.copyOf(refs.values());
            validateSelection(anchor, relation, pairs, structures, refs);
            basis = new Basis(
                    structures,
                    original.notes(),
                    original.foreignKey()
                            && before.getPairs().equals(pairs)
                            && original.structures().stream().allMatch(structures::contains));
        }
        var definition = new Definition(
                text(input.getName()),
                text(input.getMeaning()),
                text(input.getRule()),
                text(input.getUsage()),
                pairs,
                basis.structures().stream().map(StructureRef::fieldId).toList(),
                defaultMetric,
                input.getMetricRules() == null ? before.getMetricRules() : input.getMetricRules(),
                input.getRelationWindow() == null ? before.getRelationWindow() : input.getRelationWindow());
        return new Prepared(definition, basis);
    }

    /**
     * 保证完整连接键定位到同一对表，且至少一端是当前治理对象。
     */
    private void validateSelection(
            long anchor,
            boolean relation,
            List<Pair> pairs,
            List<StructureRef> structures,
            Map<String, StructureRef> refs) {
        String object = Long.toString(anchor);
        if (structures.stream().noneMatch(ref -> object.equals(ref.objectId()))) {
            // 指标和关联都必须真实涉及当前页面对象。
            throw BizIllegalException.invalid("请为当前治理对象选择依赖字段");
        }
        if (relation) {
            if (pairs.isEmpty() || pairs.stream().distinct().count() != pairs.size()) {
                // 复合关系必须包含明确且不重复的完整字段对。
                throw BizIllegalException.invalid("请选择不重复的连接字段对");
            }
            String left = refs.get(pairs.get(0).left()).objectId();
            String right = refs.get(pairs.get(0).right()).objectId();
            if (left.equals(right)
                    || !(object.equals(left) || object.equals(right))
                    || pairs.stream()
                            .anyMatch(pair -> !left.equals(refs.get(pair.left()).objectId())
                                    || !right.equals(refs.get(pair.right()).objectId()))) {
                // 防止混合多张表的字段构建一条不明确的关系。
                throw BizIllegalException.invalid("连接字段必须属于相同的两张同源表");
            }
        }
    }

    /**
     * 人工依赖仅接受页面定向选择的真实字段。
     */
    private StructureRef structure(Source source, GovernanceTargetDTO target) {
        if (!"COLUMN".equals(target.getKind())) {
            // 表说明依赖由确切字段所属对象推导，不能伪造字段身份。
            throw BizIllegalException.invalid("请选择真实字段");
        }
        return structure(source, target.getObjectId(), target.getTargetId());
    }

    /**
     * 固定当前成功目录里的实际字段与所属表版本。
     */
    private StructureRef structure(Source source, String object, String field) {
        var context = entries.get(source, GovernanceTarget.column(source.id(), Ids.parse(object), Ids.parse(field)));
        if (!"AVAILABLE".equals(context.availability())) {
            // 已移除或身份待核实的目标不能作为当前依赖。
            throw BizIllegalException.invalid("当前字段不可作为治理依赖");
        }
        return new StructureRef(
                object,
                Ids.text(context.entry().observation().revisionId()),
                field,
                Ids.text(context.columnRevision()),
                qualified(context.entry()) + "." + context.field().name(),
                context.field().nativeType());
    }

    /**
     * 对模型结果做同源、方向、完整键及来源引用验证。
     */
    private Prepared prepare(DiscoveryInput input, List<Note> inputs, Proposal proposal) {
        if (proposal == null
                || text(proposal.name()).isBlank()
                || proposal.name().length() > 80) {
            // 不生成无法被办理的空白条目。
            return null;
        }
        var scope = input.scope();
        var pairs = proposal.pairs() == null ? List.<Pair>of() : proposal.pairs();
        var fieldIds = new LinkedHashSet<String>();
        boolean foreignKey = false;
        if ("RELATION".equals(scope.kind())) {
            // 同一条关系只能连接两个真实同源表，完整字段对同向。
            if (proposal.metricRules() != null
                    || pairs.isEmpty()
                    || pairs.size() > 12
                    || pairs.stream().distinct().count() != pairs.size()) {
                return null;
            }
            String leftId = null;
            String rightId = null;
            for (Pair pair : pairs) {
                // 只使用当次目录列入范围的稳定字段标识。
                var left = input.refs().get(pair.left());
                var right = input.refs().get(pair.right());
                if (left == null
                        || right == null
                        || left.objectId().equals(right.objectId())
                        || leftId != null && (!leftId.equals(left.objectId()) || !rightId.equals(right.objectId()))) {
                    return null;
                }
                leftId = left.objectId();
                rightId = right.objectId();
                fieldIds.add(left.fieldId());
                fieldIds.add(right.fieldId());
            }
            if (!scope.anchor().equals(leftId) && !scope.anchor().equals(rightId)) {
                return null;
            }
            foreignKey = scope.tables().stream()
                    .flatMap(table -> table.foreignKeys().stream())
                    .anyMatch(key -> sameKey(key, pairs));
        } else {
            // 指标必须关联当前表，公式涉及的字段也必须来自当次目录。
            if (proposal.relationWindow() != null
                    || !pairs.isEmpty()
                    || proposal.fields() == null
                    || proposal.fields().isEmpty()) {
                return null;
            }
            fieldIds.addAll(proposal.fields());
            fieldIds.addAll(MetricRules.fieldIds(proposal.metricRules()));
        }
        if (fieldIds.size() > 30 || !input.refs().keySet().containsAll(fieldIds)) {
            return null;
        }
        var structures = fieldIds.stream().map(input.refs()::get).toList();
        if (structures.stream().noneMatch(ref -> scope.anchor().equals(ref.objectId()))) {
            return null;
        }
        var noteRefs = citations(proposal.evidence(), inputs);
        if ("RELATION".equals(scope.kind()) && !foreignKey && noteRefs.isEmpty()) {
            // 同名字段无法单独证明关系，必须有外键或实际资料。
            return null;
        }
        if ("METRIC".equals(scope.kind())
                && noteRefs.isEmpty()
                && fieldIds.stream().noneMatch(id -> scope.tables().stream()
                        .flatMap(table -> table.fields().stream())
                        .anyMatch(field -> id.equals(field.id()) && (field.primary() || numeric(field.type()))))) {
            // 无资料时只给有记录标识或真实数量字段的指标线索。
            return null;
        }
        var definition = new Definition(
                text(proposal.name()),
                text(proposal.meaning()),
                text(proposal.rule()),
                text(proposal.usage()),
                pairs,
                List.copyOf(fieldIds),
                false,
                proposal.metricRules(),
                proposal.relationWindow());
        if (List.of(definition.getMeaning(), definition.getRule(), definition.getUsage()).stream()
                .anyMatch(value -> value.length() > 4000)) {
            return null;
        }
        references(definition, structures, List.of());
        return new Prepared(definition, new Basis(structures, noteRefs, foreignKey));
    }

    /**
     * 比较完整键成员，允许一个固定外键被从目标端解释。
     */
    private boolean sameKey(List<Pair> key, List<Pair> proposal) {
        return key.size() == proposal.size()
                && (key.containsAll(proposal)
                        || key.stream()
                                .map(pair -> new Pair(pair.right(), pair.left()))
                                .toList()
                                .containsAll(proposal));
    }

    /**
     * 必须回指真实输入列表和实际正文范围。
     */
    private List<NoteRef> citations(List<Evidence> evidence, List<Note> notes) {
        if (evidence == null) {
            return List.of();
        }
        var selected = new LinkedHashSet<NoteRef>();
        for (Evidence ref : evidence) {
            // 无法定位的模型引用不进入候选。
            var note = notes.stream()
                    .filter(value -> Long.toString(value.noteId()).equals(ref.noteId()))
                    .findFirst()
                    .orElse(null);
            if (note == null) {
                continue;
            }
            boolean valid = ref.attachmentId() != null
                    ? note.files().stream()
                            .anyMatch(file -> Long.toString(file.id()).equals(ref.attachmentId()))
                    : ref.start() != null
                            && ref.end() != null
                            && ref.start() >= 0
                            && ref.end() > ref.start()
                            && ref.end() <= note.body().length();
            if (valid) {
                // 仅保存确切版本与位置，不复制原文。
                selected.add(new NoteRef(
                        ref.noteId(),
                        Long.toString(note.revisionId()),
                        note.revision(),
                        note.title(),
                        ref.attachmentId(),
                        ref.start(),
                        ref.end()));
            }
        }
        return List.copyOf(selected);
    }

    /**
     * 技术引用须能在给出的实际字段集合中找到。
     */
    private DefinitionReview.Decision references(Definition value, List<StructureRef> structures, List<JoinKey> keys) {
        var result = review.inspect(value, keys);
        for (var qualified : result.references()) {
            // 只核验确切目录引用，不读正文决定依赖。
            if (structures.stream()
                    .noneMatch(ref -> ref.label().equalsIgnoreCase(qualified)
                            || ref.label()
                                    .toLowerCase(Locale.ROOT)
                                    .endsWith("." + qualified.toLowerCase(Locale.ROOT)))) {
                // 只允许回显用户已提交的完整技术标识。
                String suffix = qualified.length() <= 160 && value.getRule().contains(qualified) ? "：" + qualified : "";
                throw BizIllegalException.invalid("技术引用未纳入当前依赖" + suffix);
            }
        }
        return result;
    }

    /**
     * 知识核对与候选审核沿用同样的结构和确认检查，知识批次可复用目录上下文。
     */
    private List<Dependency> dependencies(
            Source origin, Basis basis, Function<GovernanceTarget, GovernanceEntries.Context> read) {
        var targets = new LinkedHashSet<GovernanceTarget>();
        var checkedFields = new LinkedHashMap<GovernanceTarget, GovernanceEntries.Context>();
        // 以对象、原修订、现修订为键，一次审核中同一结构推进只读取一次历史观察。
        var additiveRevisions = new LinkedHashMap<List<Long>, Boolean>();
        for (StructureRef ref : basis.structures()) {
            // 优先检查发现时的技术依赖仍有效。
            var object = Ids.parse(ref.objectId());
            var target = GovernanceTarget.column(origin.id(), object, Ids.parse(ref.fieldId()));
            var field = checkedFields.computeIfAbsent(target, read);
            if (!"AVAILABLE".equals(field.availability())
                    || !ref.fieldRevision().equals(Ids.text(field.columnRevision()))
                    || !ref.objectRevision()
                                    .equals(Ids.text(field.entry().observation().revisionId()))
                            && !additiveRevisions.computeIfAbsent(
                                    List.of(
                                            object,
                                            Ids.parse(ref.objectRevision()),
                                            field.entry().observation().revisionId()),
                                    key -> catalog.additiveRevision(
                                            origin, field.entry(), Ids.parse(ref.objectRevision())))) {
                // 只在原列和对象键完整保持不变的新增列采集中允许沿用确认。
                throw BizIllegalException.state("来源结构已变化，请重新发现：" + ref.label());
            }
            targets.add(GovernanceTarget.table(origin.id(), object));
            targets.add(target);
        }
        for (NoteRef ref : basis.notes()) {
            // 原资料撤下或实质更新后不能用旧候选走新审核。
            var prior = notes.revision(origin.id(), Ids.parse(ref.noteId()), Ids.parse(ref.revisionId()));
            if (!notes.current(origin.id(), prior.noteId()).equivalent(prior)) {
                throw BizIllegalException.state("业务依据已变化，请重新发现：" + ref.title());
            }
        }
        return targets.stream()
                .map(target -> {
                    // 字段在上面已读到同一结构和物化条目，核对确认修订时复用该条目。
                    var context = checkedFields.get(target);
                    return confirmed(target, context == null ? read.apply(target) : context);
                })
                .toList();
    }

    /**
     * 要求依赖的当前已保存定义就是其最后一次确认。
     */
    private Dependency confirmed(GovernanceTarget target, GovernanceEntries.Context context) {
        var item = context.item();
        if (!"AVAILABLE".equals(context.availability())
                || item == null
                || item.getHeadRevisionId() == null
                || !Objects.equals(item.getHeadRevisionId(), item.getLastConfirmedRevisionId())) {
            var label = context.field() == null
                    ? qualified(context.entry())
                    : context.field().name();
            throw BizIllegalException.state("请先确认依赖：" + label);
        }
        return new Dependency(target.object(), target.kind(), target.target(), item.getHeadRevisionId());
    }

    /**
     * 将关联或指标当前确认连同固定依赖交付给知识模块。
     */
    GovernanceFactVO confirmedForKnowledge(
            Source source, GovernanceTarget target, Function<GovernanceTarget, GovernanceEntries.Context> read) {
        var row = candidates.read(source.id(), target.object(), target.target());
        if (row == null || !row.kind().equals(target.kind())) {
            throw BizIllegalException.missing();
        }
        var candidate = view(row, source, read);
        var anchor = read.apply(GovernanceTarget.table(source.id(), target.object()));
        if (candidate.getDefinition() == null) {
            throw BizIllegalException.denied();
        }
        if (!"CONFIRMED".equals(candidate.getState()) || !"AVAILABLE".equals(anchor.availability())) {
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "关联或指标的审核依据需要复核");
        }
        var refs = List.of(json.read(row.dependencies(), Dependency[].class)).stream()
                .map(ref -> new GovernanceTarget(source.id(), ref.object(), ref.kind(), ref.target()).view())
                .toList();
        return new GovernanceFactVO(
                target.view(),
                Ids.text(candidates.revisionId(row.id(), row.version())),
                anchor.entry().generation(),
                Long.toString(anchor.structureRevision()),
                candidate.getDefinition().getName(),
                json.mapper().valueToTree(candidate.getDefinition()),
                refs);
    }

    /**
     * 候选可回读，资料没有查看权限时只返回安全结构和状态。
     */
    private GovernanceCandidateVO view(Candidate row, Source source) {
        return view(row, source, target -> entries.get(source, target));
    }

    /**
     * 在文档核对中复用已读取的依赖目录，保持与常规回看一致的资料权限。
     */
    private GovernanceCandidateVO view(
            Candidate row, Source source, Function<GovernanceTarget, GovernanceEntries.Context> read) {
        var basis = json.read(row.evidence(), Basis.class);
        boolean visible =
                (!row.usedBusinessNotes() && basis.notes().isEmpty() || permissions.has("business-notes.view"))
                        && canViewSamples(row);
        var result = new GovernanceCandidateVO();
        result.setId(Long.toString(row.id()));
        result.setKind(row.kind());
        result.setRequestId(row.requestId());
        result.setSnapshotId(Long.toString(row.snapshotId()));
        result.setVersion(row.version());
        String state = row.state();
        if ("CONFIRMED".equals(state)) {
            // 依赖再次改变后保留原确认版本，当前提示复核。
            try {
                var current = dependencies(source, basis, read);
                var recorded = List.of(json.read(row.dependencies(), Dependency[].class));
                if (!current.equals(recorded)) {
                    // 比较依赖的实际编号，避免 JSON 数字节点的宽度影响状态。
                    state = "REVIEW";
                }
            } catch (BizIllegalException stale) {
                // 依赖不可用时保留历史确认，提示重新核对。
                state = "REVIEW";
            }
        }
        result.setState(state);
        result.setDefinition(visible ? json.read(row.content(), Definition.class) : null);
        result.setBasis(visible ? basis : new Basis(basis.structures(), List.of(), basis.foreignKey()));
        return result;
    }

    /**
     * 原发现可能从关联的另一端进入回看，样本仍按原任务所在表核权。
     */
    private boolean canViewSamples(Candidate row) {
        return !row.usedSamples()
                || sampleAccess.allowsResult(
                        UserContext.getUser(),
                        row.sourceId(),
                        row.objectId(),
                        sampleAttempts.attempts(row.requestId()));
    }

    /**
     * 取得确切观察的显示路径。
     */
    private String qualified(Entry entry) {
        var object = entry.observation().structure().object();
        return object.schema() == null || object.schema().isBlank()
                ? object.name()
                : object.schema() + "." + object.name();
    }

    /**
     * 判断可参与计算的物理字段类型。
     */
    private boolean numeric(String type) {
        return type.toUpperCase(Locale.ROOT).matches(".*(INT|DECIMAL|NUMERIC|REAL|FLOAT|DOUBLE).*");
    }

    /**
     * 文本持久化前统一去除边缘空白。
     */
    private String text(String value) {
        return value == null ? "" : value.strip();
    }

    /**
     * 取得固定大小的完整候选身份。
     */
    private String digest(String signature) {
        try {
            // SHA-256 只用于幂等指纹，不替代业务权限。
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(signature.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * @param scope 只交给模型的实有目录
     * @param refs 服务端确切字段查找表
     */
    record DiscoveryInput(Scope scope, Map<String, StructureRef> refs) {}

    /**
     * @param definition 已核对的候选正文
     * @param basis 原始实际证据
     */
    private record Prepared(Definition definition, Basis basis) {}

    /**
     * @param object 当前实际对象
     * @param kind 表说明或字段
     * @param target 稳定条目身份
     * @param revision 已确认定义修订
     */
    private record Dependency(long object, String kind, long target, long revision) {}
}
