package com.dataocean.module.governance.service.impl;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;
import com.dataocean.module.governance.entity.vo.GovernanceFactOptionVO;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.governance.mapper.GovernanceKnowledgeMapper;
import com.dataocean.module.governance.mapper.GovernanceKnowledgeMapper.Ref;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.governance.service.impl.GovernanceEntries.Context;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 统一核对 D 批所用的 C 批确认，原文仍按各自权限管理。
 */
@Service
@RequiredArgsConstructor
public class GovernanceKnowledge implements GovernanceKnowledgeService {

    /**
     * 知识交接支持的治理类别。
     */
    private static final Set<String> KINDS = Set.of("TABLE", "COLUMN", "RELATION", "METRIC");

    /**
     * 读取源内稳定治理目标。
     */
    private final GovernanceKnowledgeMapper reads;

    /**
     * 表说明、字段的权威目录与复核状态。
     */
    private final GovernanceEntries entries;

    /**
     * 直接复用治理条目对确认和当前禁止的判断。
     */
    private final GovernanceQueries queries;

    /**
     * 仅解析已通过使用核验的业务定义。
     */
    private final JsonCodec json;

    /**
     * 关联及指标的已审核定义与依赖。
     */
    private final GovernanceDiscovery discovery;

    /**
     * 按同源名称检索确认身份，逐条复核办理人当前可见的治理修订。
     */
    @Override
    public PageVO<GovernanceFactOptionVO> list(
            Source source, String kind, Long object, String keyword, PageQuery query) {
        // 类型是业务白名单，搜索条件不得改变实际来源。
        if (kind != null && !KINDS.contains(kind)) {
            throw BizIllegalException.invalid("请选择治理条目类型");
        }
        var page = query.<Ref>toFixedOrderMpPage();
        String search = keyword == null || keyword.isBlank() ? null : keyword.strip();
        var read = entries.reader(source);
        if (search == null) {
            // 通用选择器仍能回看不可用条目的稳定身份与状态。
            page.setOptimizeCountSql(false);
            return PageVO.from(
                    reads.confirmed(page, source.id(), kind, object, null), row -> option(source, row, read));
        }
        var choices = new ArrayList<GovernanceFactOptionVO>();
        long shown = 1;
        long total = 0;
        for (long cursor = 1; ; cursor++) {
            // 关键词可能命中受限的原始定义。先复核候选权限，再计算对外的分页和总数。
            var batch = new Page<Ref>(cursor, 100, false);
            var rows = reads.confirmed(batch, source.id(), kind, object, search).getRecords();
            for (var row : rows) {
                // 保持既有可见性规则，命中但不可读取的名称不计入检索结果。
                var current = option(source, row, read);
                if (current.getFact() == null) {
                    continue;
                }
                long matchedPage = total++ / page.getSize() + 1;
                if (matchedPage <= page.getCurrent()) {
                    // 只保留截至请求页的最后一页，撤权或筛选导致越界时无需二次读取。
                    if (matchedPage != shown) {
                        shown = matchedPage;
                        choices.clear();
                    }
                    choices.add(current);
                }
            }
            if (rows.size() < batch.getSize()) {
                // 最后一个读取批次已经覆盖全部匹配。
                break;
            }
        }
        return new PageVO<>(choices, total, shown, page.getSize());
    }

    /**
     * 回读实际确认，仅在有权限且仍可用时返回候选正文。
     */
    private GovernanceFactOptionVO option(Source source, Ref row, Function<GovernanceTarget, Context> read) {
        var target = new GovernanceTarget(source.id(), row.objectId(), row.kind(), row.targetId());
        try {
            return new GovernanceFactOptionVO(target.view(), confirmed(source, target, false, read), null);
        } catch (BizIllegalException rejected) {
            // 原有选择器只回传失效身份，检索时不计入匹配结果。
            return new GovernanceFactOptionVO(target.view(), null, "当前定义待复核或无法查看");
        }
    }

    /**
     * 从当前来源读取已确认且仍有效的治理依据，供知识文档绑定目标。
     */
    @Override
    public GovernanceFactVO require(Source source, GovernanceTarget target) {
        return confirmed(source, target, false, entries.reader(source));
    }

    /**
     * 逐项核对当前治理和依赖，同一条目在本轮文档检查内只装配一次。
     */
    @Override
    public Map<GovernanceTarget, GovernanceFactVO> requireAll(Source source, List<GovernanceTarget> targets) {
        var fields = targets.stream()
                .filter(target ->
                        target.source() == source.id() && (target.isColumn() || "TABLE".equals(target.kind())))
                .distinct()
                .toList();
        var read = entries.reader(source, fields);
        var ids = fields.stream()
                .map(read)
                .filter(entry -> "AVAILABLE".equals(entry.availability()) && entry.item() != null)
                .map(entry -> entry.item().getId())
                .toList();
        Map<Long, GovernanceRevisionPO> revisions = ids.isEmpty()
                ? Map.of()
                : reads.availableRevisions(source.id(), ids).stream()
                        .collect(Collectors.toMap(GovernanceRevisionPO::getItemId, Function.identity()));
        var facts = new LinkedHashMap<GovernanceTarget, GovernanceFactVO>();
        for (var target : targets) {
            // 同一事实被多个章节引用时，其固定修订仍由知识模块逐项核对。
            facts.computeIfAbsent(
                    target,
                    key -> confirmed(source, key, read, entry -> {
                        // 目录读取与正文读取之间若切换了确认修订，不能用新版回填本次检查。
                        var item = entry.item();
                        var revision = item == null ? null : revisions.get(item.getId());
                        return revision != null
                                        && revision.getId().equals(item.getHeadRevisionId())
                                        && revision.getId().equals(item.getLastConfirmedRevisionId())
                                ? revision
                                : null;
                    }));
        }
        return facts;
    }

    /**
     * 只在回退核对时读取受限对象的业务依据，生产使用资格不受此调用影响。
     */
    @Override
    public GovernanceFactVO requireRollbackBasis(Source source, GovernanceTarget target) {
        return confirmed(source, target, true, entries.reader(source));
    }

    /**
     * 同源结构和确认身份在两种核对中使用同一实际来源。
     */
    private GovernanceFactVO confirmed(
            Source source, GovernanceTarget target, boolean rollback, Function<GovernanceTarget, Context> read) {
        return confirmed(source, target, read, entry -> queries.confirmedForKnowledge(entry, rollback));
    }

    /**
     * 批量与单条只在正文读取方式上有差别，候选依赖、目录身份与事实组装共用同一入口。
     */
    private GovernanceFactVO confirmed(
            Source source,
            GovernanceTarget target,
            Function<GovernanceTarget, Context> read,
            Function<Context, GovernanceRevisionPO> revision) {
        if (source.id() != target.source() || !KINDS.contains(target.kind())) {
            throw BizIllegalException.missing();
        }
        if ("RELATION".equals(target.kind()) || "METRIC".equals(target.kind())) {
            // 候选服务读取其固定审核修订和依赖，不由知识入口重新解释规则。
            return discovery.confirmedForKnowledge(source, target, read);
        }
        if (!target.isColumn() && target.target() != target.object()) {
            throw BizIllegalException.missing();
        }
        var entry = read.apply(target);
        var item = revision.apply(entry);
        if (item == null) {
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "所选治理定义尚未确认、待复核或已禁止使用");
        }
        String label = qualified(entry.entry())
                + (target.isColumn() ? "." + entry.field().name() : " · 表说明");
        var dependencies = target.isColumn()
                ? List.of(GovernanceTarget.table(source.id(), target.object()).view())
                : List.<GovernanceTargetVO>of();
        return new GovernanceFactVO(
                target.view(),
                Long.toString(item.getId()),
                entry.entry().generation(),
                Long.toString(entry.structureRevision()),
                label,
                json.mapper().readTree(item.getContent()),
                dependencies);
    }

    /**
     * 展示名来源于当前稳定目录，仅用于定位。
     */
    static String qualified(Entry entry) {
        var object = entry.observation().structure().object();
        return object.schema() == null || object.schema().isBlank()
                ? object.name()
                : object.schema() + "." + object.name();
    }
}
