package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.knowledge.entity.po.KnowledgeReleaseCandidatePO;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper.Build;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper;
import com.dataocean.module.knowledge.service.KnowledgeBuildWire.Evidence;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex.Chunk;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.PinnedEvidence;
import com.dataocean.module.model.service.ModelRegistry;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.Plan;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/**
 * 复验按限定表名回读冻结发布时的授权、血缘及编译结果。
 */
class QueryCorpusTest {

    /**
     * 同一源上的两个模式均可存在同名物理表。
     */
    private static final long SOURCE = 72L;

    /**
     * 当前轮次只固定这个发布版本。
     */
    private static final long BINDING = 6L;

    /**
     * 模拟平台库中的目录、冻结片段及已发布文档。
     */
    private final KnowledgeVersionService versions = mock(KnowledgeVersionService.class);

    /**
     * 提供候选知识及已构建索引的读取结果。
     */
    private final KnowledgeBuildMapper builds = mock(KnowledgeBuildMapper.class);

    /**
     * 控制本轮来源的目录与结构状态。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 解析测试样例中的结构化知识内容。
     */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /**
     * 沿用应用的序列化规则读取固定知识快照。
     */
    private final JsonCodec json = new JsonCodec(mapper);

    /**
     * 模拟已启用且具有固定连接修订的物流来源。
     */
    private final Source source = new Source(SOURCE, "物流", "ENABLED", 4L, 3L, 1, false, null, null, null, null);

    /**
     * 可选择当前发布并核对实际候选快照。
     */
    private final KnowledgePublicationMapper publications = mock(KnowledgePublicationMapper.class);

    /**
     * 候选指纹来自平台库中的冻结快照。
     */
    private final KnowledgeReleaseCandidateMapper candidates = mock(KnowledgeReleaseCandidateMapper.class);

    /**
     * 核对向量模型请求使用原修订及受控预算。
     */
    private final ModelRegistry models = mock(ModelRegistry.class);

    /**
     * 仅替换平台读写，使用实际补查、片段验证和 SQL 编译。
     */
    private final QueryCorpus corpus =
            new QueryCorpus(new KnowledgeQueryIndex(publications, candidates, builds), versions, catalog, models, json);

    /**
     * 创建同一发布中两个不同物理对象的片段。
     */
    @BeforeEach
    void setUp() {
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(BINDING);
        when(binding.buildId()).thenReturn("verified-build");
        when(binding.documentRevisionId()).thenReturn(4L);
        when(versions.requireForQuery(SOURCE, BINDING)).thenReturn(binding);
        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenReturn(binding);
        var build = mock(Build.class);
        when(build.verifiedChunks()).thenReturn(2);
        when(builds.get("verified-build")).thenReturn(build);
        when(builds.chunks("verified-build"))
                .thenReturn(List.of(
                        new Chunk(0, "异表正文", json.write(List.of(evidence(21, "TABLE", 21, 101))), "b"),
                        new Chunk(
                                1,
                                "原表正文",
                                json.write(List.of(evidence(11, "TABLE", 11, 102), evidence(11, "COLUMN", 12, 103))),
                                "a")));
        when(catalog.source(SOURCE, false)).thenReturn(source);
        when(catalog.current(source, 21)).thenReturn(table(21, "biz_b"));
        when(catalog.current(source, 11)).thenReturn(table(11, "biz_a"));
        var table = GovernanceTarget.table(SOURCE, 11);
        var column = GovernanceTarget.column(SOURCE, 11, 12);
        var other = GovernanceTarget.table(SOURCE, 21);
        var facts = Map.of(
                new Reference(1, SOURCE, 11, 1, "TABLE", 11, 102, 11, true, "妥投线路"),
                new GovernanceFactVO(table.view(), "102", 1, "11", "妥投线路", mapper.readTree("{}"), List.of()),
                new Reference(1, SOURCE, 11, 1, "COLUMN", 12, 103, 12, true, "线路"),
                new GovernanceFactVO(
                        column.view(), "103", 1, "12", "线路", mapper.readTree("{\"meaning\":\"线路\"}"), List.of()),
                new Reference(1, SOURCE, 21, 1, "TABLE", 21, 101, 21, true, "异表"),
                new GovernanceFactVO(other.view(), "101", 1, "21", "异表", mapper.readTree("{}"), List.of()));
        when(versions.readPinnedEvidenceForQuery(SOURCE, BINDING))
                .thenReturn(new PinnedEvidence(source, binding, facts));
    }

    /**
     * 冻结只取获准发布，索引恢复须核对实际候选、片段摘要和当次向量修订。
     */
    @Test
    void freezesOnlyUsablePublicationsAndVerifiedIndexFacts() {
        var usable = versions.requireForQuery(SOURCE, BINDING);
        when(usable.candidateId()).thenReturn(60L);
        when(usable.embeddingRevisionId()).thenReturn(33L);
        when(usable.collectionName()).thenReturn("fixture-index");

        var withdrawn = mock(Binding.class);
        when(withdrawn.id()).thenReturn(7L);
        when(versions.requireForQuery(SOURCE, 7L)).thenThrow(BizIllegalException.denied());
        var page = new Page<Binding>(1, 9, false).setRecords(List.of(usable, withdrawn));
        when(publications.current(any(), eq(SOURCE), isNull(), eq(""), eq(""), isNull()))
                .thenReturn(page);
        assertThat(corpus.bindings(SOURCE)).containsExactly(BINDING);

        var candidate = new KnowledgeReleaseCandidatePO();
        candidate.setFingerprint("frozen-fingerprint");
        when(candidates.selectById(60L)).thenReturn(candidate);
        var index = corpus.indexes(SOURCE, List.of(BINDING)).get(0);
        assertThat(index.collection()).isEqualTo("fixture-index");
        assertThat(index.fingerprint()).isEqualTo("frozen-fingerprint");
        assertThat(index.fragments()).extracting(item -> item.digest()).containsExactly("b", "a");
        verify(models).revisionReference(33L);

        when(candidates.selectById(60L)).thenReturn(null);
        assertThatThrownBy(() -> corpus.indexes(SOURCE, List.of(BINDING)))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("TECHNICAL_FAILURE");

        page.setRecords(Collections.nCopies(9, usable));
        assertThatThrownBy(() -> corpus.bindings(SOURCE))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RESOURCE_EXCEEDED");
    }

    /**
     * 首批暂停的发布不占上限，后续页的有效发布仍进入原轮次。
     */
    @Test
    void countsOnlyUsablePublicationsAcrossPages() {
        var latest = LongStream.iterate(16, id -> id >= 8, id -> id - 1)
                .mapToObj(id -> {
                    // 模拟仓库按发布编号倒序返回当前指针。
                    var binding = mock(Binding.class);
                    when(binding.id()).thenReturn(id);
                    return binding;
                })
                .toList();
        when(versions.requireForQuery(SOURCE, 16L)).thenThrow(BizIllegalException.state("已暂停"));
        when(versions.requireForQuery(SOURCE, 15L)).thenThrow(BizIllegalException.state("已暂停"));
        var older = mock(Binding.class);
        when(older.id()).thenReturn(7L);
        when(publications.current(any(), eq(SOURCE), isNull(), eq(""), eq(""), isNull()))
                .thenReturn(new Page<Binding>(1, 9, false).setRecords(latest));
        when(publications.current(any(), eq(SOURCE), isNull(), eq(""), eq(""), eq(8L)))
                .thenReturn(new Page<Binding>(1, 9, false).setRecords(List.of(older)));

        assertThat(corpus.bindings(SOURCE)).containsExactly(14L, 13L, 12L, 11L, 10L, 9L, 8L, 7L);
    }

    /**
     * 即使没有向量命中，也能从授权发布补到明确指定物理对象的正式依据。
     */
    @Test
    void findsAndCompilesOnlyTheRequestedPublishedTable() {
        var scope = corpus.targetedScope(
                SOURCE,
                List.of(BINDING),
                List.of(),
                java.util.Set.of(new QueryTableSelection.Name("biz_a", "deliveries")));
        assertThat(scope.requiredObjects()).containsExactly("11");
        assertThat(scope.bases()).hasSize(1);
        var basis = scope.bases().get(0);
        assertThat(basis.text()).isEqualTo("原表正文");
        var plan = new Plan(
                "READY", null, "6", "VALUES", null, null, List.of(new Field("deliveries", "route")), List.of());
        var compiled = new QuerySql().compile(basis, plan, false, "logistics");
        assertThat(compiled.sql()).contains("FROM \"biz_a\".\"deliveries\"");
        verify(versions).readPinnedEvidenceForQuery(SOURCE, BINDING);
    }

    /**
     * 点分文本未指向实际表时，定向查询不扩展授权范围，也不替用户选择另一份发布。
     */
    @Test
    void preservesRecallWhenDottedTextIsNotATable() {
        var recalled = List.of(mock(QueryCorpus.Basis.class));
        var scope = corpus.targetedScope(SOURCE, List.of(BINDING), recalled, java.util.Set.of());
        assertThat(scope.requiredObjects()).isEmpty();
        assertThat(scope.bases()).isEqualTo(recalled);
        verify(versions, never()).readPinnedEvidenceForQuery(SOURCE, BINDING);
    }

    /**
     * 冻结范围内找不到指定对象时，不能使用另一张同名表。
     */
    @Test
    void reportsKnowledgeGapAfterTheAuthorizedLookup() {
        assertThatThrownBy(() -> corpus.targetedScope(
                        SOURCE,
                        List.of(BINDING),
                        List.of(),
                        java.util.Set.of(new QueryTableSelection.Name("biz_c", "deliveries"))))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
        verify(versions, never()).readPinnedEvidenceForQuery(SOURCE, BINDING);
    }

    /**
     * 补查仍按当前授权验证发布，撤权后不读取片段。
     */
    @Test
    void rechecksAuthorizationBeforeReadingSupplementaryEvidence() {
        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenThrow(BizIllegalException.denied());
        assertThatThrownBy(() -> corpus.targetedScope(
                        SOURCE,
                        List.of(BINDING),
                        List.of(),
                        java.util.Set.of(new QueryTableSelection.Name("biz_a", "deliveries"))))
                .isInstanceOf(BizIllegalException.class);
        verify(builds, never()).chunks("verified-build");
        verify(versions, never()).readPinnedEvidenceForQuery(SOURCE, BINDING);
    }

    /**
     * 同一批候选共用绑定核对和片段读取，后续核对仍会发现撤权。
     */
    @Test
    void readsTheVerifiedPublicationOncePerCandidatePass() {
        var hits = List.of(new Hit("6", 1, "a"), new Hit("6", 0, "b"));

        assertThat(corpus.bases(SOURCE, hits))
                .extracting(QueryCorpus.Basis::text)
                .containsExactly("原表正文", "异表正文");
        verify(versions).readPinnedEvidenceForQuery(SOURCE, BINDING);
        verify(builds).chunks("verified-build");
        verify(catalog).current(source, 11);

        when(versions.readPinnedEvidenceForQuery(SOURCE, BINDING)).thenThrow(BizIllegalException.denied());
        assertThatThrownBy(() -> corpus.bases(SOURCE, hits)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 构造固定版本保存的对象级或字段级证据。
     */
    private Evidence evidence(long object, String kind, long target, long revision) {
        return new Evidence(
                Long.toString(object), 1, kind, Long.toString(target), Long.toString(revision), Long.toString(target));
    }

    /**
     * 模拟当前快照中能够核对身份和列修订的物理表。
     */
    private Entry table(long id, String schema) {
        var ref = new ObjectRef("logistics", schema, "deliveries", "TABLE", null, null, null);
        var structure = new Structure(ref, List.of(), List.of(), List.of(), List.of());
        var observation = new Observation(id, 1, 1L, id, null, null, null, structure, null);
        return new Entry(
                id,
                1,
                false,
                observation,
                List.of(new Column(id + 1, id + 1, "route", "character varying", false, "", 1)));
    }

    /**
     * 历史原章节排在第九位时仍保留，其他修订或未授权绑定拒绝。
     */
    @Test
    void pinsTheActualHistoricalFragmentBeforeWindowing() {
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(6L);
        when(binding.buildId()).thenReturn("build");
        when(binding.documentRevisionId()).thenReturn(8L);
        var candidates = new ArrayList<QueryCorpus.Basis>();
        for (int i = 0; i < 12; i++) {
            var basis = mock(QueryCorpus.Basis.class);
            when(basis.binding()).thenReturn(binding);
            when(basis.ordinal()).thenReturn(i);
            candidates.add(basis);
        }
        var usage = new QueryUsage(
                2,
                List.of(new QueryUsage.KnowledgeRef("6", "build", "8", 8, List.of("QUERY_BASIS"))),
                List.of(),
                List.of(),
                List.of());
        var ranked = corpus.retainHistory(1L, List.of(6L), candidates, usage);
        assertThat(ranked).hasSize(12);
        assertThat(ranked.get(0)).isSameAs(candidates.get(8));
        assertThatThrownBy(() -> corpus.retainHistory(1L, List.of(7L), candidates, usage))
                .isInstanceOf(QueryFailure.class);
        when(binding.buildId()).thenReturn("new-build");
        assertThatThrownBy(() -> corpus.retainHistory(1L, List.of(6L), candidates, usage))
                .isInstanceOf(QueryFailure.class);
    }
}
