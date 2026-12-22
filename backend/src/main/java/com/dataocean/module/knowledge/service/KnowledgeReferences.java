package com.dataocean.module.knowledge.service;

import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeChapterBasisVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeChapterBasisVO.Blocker;
import com.dataocean.module.knowledge.entity.vo.KnowledgeChapterBasisVO.Change;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

import org.springframework.stereotype.Component;

import cn.hutool.crypto.digest.DigestUtil;
import lombok.RequiredArgsConstructor;

/**
 * 固定章节引用，按当前确认展开同源必要依赖。
 */
@Component
@RequiredArgsConstructor
public class KnowledgeReferences {

    /**
     * 治理模块核对修订、结构及当前禁止。
     */
    private final GovernanceKnowledgeService governance;

    /**
     * 依据指纹覆盖当前确认的确切治理与结构版本。
     */
    private final JsonCodec json;

    /**
     * 由来源目录核对结构是否仅增加了与原已确认范围无关的列。
     */
    private final GovernanceCatalog catalog;

    /**
     * 保存草稿时展开实际依赖并拒绝冲突。
     */
    public List<Reference> capture(Source source, KnowledgeDocumentDraftDTO body) {
        var output = new ArrayList<Reference>();
        for (int index = 0; index < body.getSections().size(); index++) {
            // 同一事实可用于不同章节，每个章节均保留自身的依据。
            var resolved = new LinkedHashMap<GovernanceTarget, Reference>();
            for (var input : body.getSections().get(index).getFacts()) {
                var target = new GovernanceTarget(
                        source.id(), Ids.parse(input.getObjectId()), input.getKind(), Ids.parse(input.getTargetId()));
                capture(
                        index,
                        target,
                        Ids.parse(input.getRevisionId()),
                        resolved,
                        new HashSet<>(),
                        fact -> governance.require(source, fact));
            }
            output.addAll(resolved.values());
        }
        return List.copyOf(output);
    }

    /**
     * 预览选定章节采用当前确认后产生的引用变化。依据未就绪时给出可定位的条目。
     */
    public KnowledgeChapterBasisVO reviewChapter(Source source, KnowledgeDocumentVO document, int index) {
        var previous = chapterReferences(source, document, index);
        try {
            var current = refreshChapter(source, index, previous);
            var changes = new ArrayList<Change>();
            // 先保留旧章节的顺序，再补入本次新增的依赖。
            var remaining = new LinkedHashMap<>(current);
            for (var entry : previous.entrySet()) {
                var before = entry.getValue();
                var after = remaining.remove(entry.getKey());
                if (!Objects.equals(before, after)) {
                    changes.add(new Change(
                            entry.getKey().view(),
                            after == null ? before.label() : after.label(),
                            Ids.text(before.factRevisionId()),
                            after == null ? null : Ids.text(after.factRevisionId())));
                }
            }
            for (var entry : remaining.entrySet()) {
                var after = entry.getValue();
                changes.add(new Change(entry.getKey().view(), after.label(), null, Ids.text(after.factRevisionId())));
            }
            return new KnowledgeChapterBasisVO(
                    document.getRevisionId(),
                    chapterFingerprint(List.copyOf(current.values())),
                    List.copyOf(changes),
                    null);
        } catch (ChapterBasisBlocked blocked) {
            return new KnowledgeChapterBasisVO(document.getRevisionId(), null, List.of(), blocked.blocker);
        }
    }

    /**
     * 阶段推进、手工修订及生成共用同一份当前引用解析。
     */
    public List<Reference> refreshChapter(Source source, KnowledgeDocumentVO document, int index) {
        return List.copyOf(refreshChapter(source, index, chapterReferences(source, document, index))
                .values());
    }

    /**
     * 对实际版本、世代和结构变化签出可重复核对的标识。
     */
    String chapterFingerprint(List<Reference> current) {
        return DigestUtil.sha256Hex(json.write(current));
    }

    /**
     * 读取原章节的固定引用，历史名称仅用于在权限范围内定位条目。
     */
    private Map<GovernanceTarget, Reference> chapterReferences(Source source, KnowledgeDocumentVO document, int index) {
        var saved = new LinkedHashMap<GovernanceTarget, Reference>();
        for (var ref : document.getReferences()) {
            if (ref.getSectionIndex() != index) {
                continue;
            }
            var id = ref.getTarget();
            var target = new GovernanceTarget(
                    source.id(), Ids.parse(id.getObjectId()), id.getKind(), Ids.parse(id.getTargetId()));
            saved.put(
                    target,
                    new Reference(
                            index,
                            source.id(),
                            target.object(),
                            ref.getGeneration(),
                            target.kind(),
                            target.target(),
                            Ids.parse(ref.getFactRevisionId()),
                            Ids.parse(ref.getStructureRevisionId()),
                            ref.isSelected(),
                            ref.getLabel()));
        }
        return saved;
    }

    /**
     * 从原章节主动引用出发，只展开当前确认仍需要的依赖。
     */
    private Map<GovernanceTarget, Reference> refreshChapter(
            Source source, int index, Map<GovernanceTarget, Reference> previous) {
        var current = new LinkedHashMap<GovernanceTarget, Reference>();
        var confirmed = new LinkedHashMap<GovernanceTarget, GovernanceFactVO>();
        Function<GovernanceTarget, GovernanceFactVO> resolve =
                target -> confirmed.computeIfAbsent(target, key -> chapterFact(source, key, previous.get(key)));
        for (var entry : previous.entrySet()) {
            if (entry.getValue().selected()) {
                var target = entry.getKey();
                long revision = Ids.parse(resolve.apply(target).getRevisionId());
                capture(index, target, revision, current, new HashSet<>(), resolve);
            }
        }
        if (current.isEmpty()) {
            throw BizIllegalException.state("当前章节缺少可用治理依据");
        }
        return current;
    }

    /**
     * 将治理待复核与具体条目关联，权限或其他错误仍依原契约返回。
     */
    private GovernanceFactVO chapterFact(Source source, GovernanceTarget target, Reference previous) {
        try {
            return governance.require(source, target);
        } catch (BizIllegalException rejected) {
            if (rejected.getCode() != ErrorCode.DEPENDENCY_STALE.getCode()) {
                throw rejected;
            }
            String label = previous == null ? "治理条目 #" + target.target() : previous.label();
            throw new ChapterBasisBlocked(new Blocker(target.view(), label, rejected.getMessage()), rejected);
        }
    }

    /**
     * 确认或发布时重核实际固定依据，普通快照推进不会替换业务修订。
     */
    public void verify(Source source, List<Reference> references) {
        verify(source, references, false, null);
    }

    /**
     * 需要正文时返回本次已经核对过的固定事实，供当前读取边界内直接组装证据。
     */
    public Map<Reference, GovernanceFactVO> readVerified(Source source, List<Reference> references) {
        var verified = new LinkedHashMap<Reference, GovernanceFactVO>();
        verify(source, references, false, verified::put);
        return Collections.unmodifiableMap(verified);
    }

    /**
     * 在保留现行禁止的前提下核对目标版本的确切结构和确认依据。
     */
    public void verifyRollbackBasis(Source source, List<Reference> references) {
        verify(source, references, true, null);
    }

    /**
     * 普通使用与回退核对共用确切引用比对，区别只在回退还原不改变使用限制。
     */
    private void verify(
            Source source,
            List<Reference> references,
            boolean rollback,
            BiConsumer<Reference, GovernanceFactVO> verified) {
        var targets = references.stream().map(stored -> target(source, stored)).toList();
        var facts = rollback ? Map.<GovernanceTarget, GovernanceFactVO>of() : governance.requireAll(source, targets);
        // 多章节或多个候选可能共用原对象修订，复用同一批次已核实的结构推进。
        var additiveRevisions = new LinkedHashMap<List<Long>, Boolean>();
        for (Reference stored : references) {
            // 检查实际世代、治理修订和结构修订，旧内容继续保留以供追溯。
            var target = target(source, stored);
            var current = rollback ? governance.requireRollbackBasis(source, target) : facts.get(target);
            if (current == null
                    || stored.sourceId() != source.id()
                    || stored.generation() != current.getGeneration()
                    || stored.factRevisionId() != Ids.parse(current.getRevisionId())
                    || stored.structureRevisionId() != Ids.parse(current.getStructureRevisionId())
                            && ("COLUMN".equals(stored.kind())
                                    || !additiveRevisions.computeIfAbsent(
                                            List.of(
                                                    stored.objectId(),
                                                    stored.structureRevisionId(),
                                                    Ids.parse(current.getStructureRevisionId())),
                                            key -> additiveObject(source, stored, current)))) {
                throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "治理依据已变化，请重新核对：" + stored.label());
            }
            if (verified != null) {
                // 仅将已通过现行治理和固定修订核对的正文交给调用方。
                verified.accept(stored, current);
            }
        }
    }

    /**
     * 字段版本仍须严格相同。表和候选只可接受原结构成员完全未改变的新增列。
     */
    private boolean additiveObject(Source source, Reference stored, GovernanceFactVO current) {
        var entry = catalog.current(source, stored.objectId());
        return entry != null
                && entry.generation() == stored.generation()
                && Objects.equals(entry.observation().revisionId(), Ids.parse(current.getStructureRevisionId()))
                && catalog.additiveRevision(source, entry, stored.structureRevisionId());
    }

    /**
     * 文档引用只在调用方核定的真实来源中定位。
     */
    private GovernanceTarget target(Source source, Reference stored) {
        return new GovernanceTarget(source.id(), stored.objectId(), stored.kind(), stored.targetId());
    }

    /**
     * 依据图以稳定身份去重，保留主动选择并检测循环。
     */
    private void capture(
            int section,
            GovernanceTarget target,
            Long expected,
            Map<GovernanceTarget, Reference> resolved,
            Set<GovernanceTarget> path,
            Function<GovernanceTarget, GovernanceFactVO> require) {
        if (path.contains(target)) {
            throw BizIllegalException.state("所选治理依据包含循环依赖");
        }
        var existing = resolved.get(target);
        if (existing != null && expected == null) {
            return;
        }
        path.add(target);
        var current = require.apply(target);
        long revision = Ids.parse(current.getRevisionId());
        if (expected != null && expected != revision) {
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "所选治理确认已变化，请重新选择");
        }
        resolved.put(
                target,
                new Reference(
                        section,
                        target.source(),
                        target.object(),
                        current.getGeneration(),
                        target.kind(),
                        target.target(),
                        revision,
                        Ids.parse(current.getStructureRevisionId()),
                        expected != null,
                        current.getLabel()));
        if (existing == null) {
            for (GovernanceTargetVO ref : current.getDependencies()) {
                // 可见性与源约束继续由治理服务处理，各分支独立清理访问路径。
                var dependency = new GovernanceTarget(
                        target.source(), Ids.parse(ref.getObjectId()), ref.getKind(), Ids.parse(ref.getTargetId()));
                capture(section, dependency, null, resolved, path, require);
            }
        }
        path.remove(target);
    }

    /**
     * 同一阻断在预览时可定位，在推进或写入时返回正式业务错误。
     */
    private static final class ChapterBasisBlocked extends BizIllegalException {

        /**
         * 本次未满足的治理条目。
         */
        private final Blocker blocker;

        /**
         * 保留原始待复核错误，并补充章节办理需要的名称。
         */
        private ChapterBasisBlocked(Blocker blocker, BizIllegalException cause) {
            super(ErrorCode.DEPENDENCY_STALE, blocker.label() + "：" + blocker.reason(), cause);
            this.blocker = blocker;
        }
    }

    /**
     * 实际治理对象及修订的固定归属。
     */
    public record Reference(
            int sectionIndex,
            long sourceId,
            long objectId,
            int generation,
            String kind,
            long targetId,
            long factRevisionId,
            long structureRevisionId,
            boolean selected,
            String label) {}
}
