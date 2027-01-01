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
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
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
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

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
     * 缺少受限字段章节时只读当前确认，不能把结果回填到可查询依据。
     */
    private final GovernanceKnowledgeService governance = mock(GovernanceKnowledgeService.class);

    /**
     * 仅替换平台读写，使用实际补查、片段验证和 SQL 编译。
     */
    private final QueryCorpus corpus = new QueryCorpus(
            new KnowledgeQueryIndex(publications, candidates, builds), versions, catalog, models, json, governance);

    /**
     * 命中同一张表但缺少受限列时只为核权提供同版名称，结构改变后不得借用。
     */
    @Test
    void verifiesOnlyTheCurrentRestrictedColumnWithoutExpandingTheCandidate() {
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "b"));
        var target = GovernanceTarget.column(SOURCE, 21, 22);
        var fact = new GovernanceFactVO(
                target.view(),
                "105",
                1,
                "22",
                "配送",
                mapper.readTree(
                        """
                        {"businessName":"线路编码","queryAliases":"运单线路","meaning":"内部说明"}
                        """),
                List.of());
        when(governance.require(source, target)).thenReturn(fact);
        assertThat(corpus.outputColumns(SOURCE, List.of(basis, basis), Set.of(22L)))
                .containsExactly(new QueryCorpus.OutputColumn("route", "线路编码", "运单线路", true));
        verify(governance).require(source, target);
        assertThat(basis.fields()).isEmpty();
        assertThat(basis.fact("COLUMN", 22)).isNull();
        fact.setStructureRevisionId("23");
        assertThat(corpus.outputColumns(SOURCE, List.of(basis), Set.of(22L))).isEmpty();
        assertThatThrownBy(() -> corpus.outputColumns(SOURCE + 1, List.of(basis), Set.of(22L)))
                .hasMessage("PERMISSION_DENIED");
    }

    /**
     * 已有字段引用时直接使用正式修订，不以新的治理内容覆盖旧发布。
     */
    @Test
    void usesPinnedColumnWithoutConsultingLaterDefinitions() {
        var basis = corpus.basis(SOURCE, new Hit("6", 1, "a"));
        assertThat(corpus.outputColumns(SOURCE, List.of(basis), Set.of(12L)))
                .containsExactly(new QueryCorpus.OutputColumn("route", "", "", true));
        verify(governance, never()).require(any(), any());
    }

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
     * 候选只能替换同一范围的生效位。冻结、向量检索和定向补查使用相同候选。
     */
    @Test
    void substitutesOneScopeWithoutReadingItsPublishedPredecessor() {
        var trial = versions.readPinnedEvidenceForQuery(SOURCE, BINDING);
        var binding = trial.binding();
        when(binding.sourceId()).thenReturn(SOURCE);
        when(binding.scopeId()).thenReturn(11L);
        when(binding.candidateId()).thenReturn(60L);
        when(binding.collectionName()).thenReturn("trial-index");
        var old = mock(Binding.class);
        when(old.id()).thenReturn(7L);
        when(old.scopeId()).thenReturn(11L);
        var other = mock(Binding.class);
        when(other.id()).thenReturn(8L);
        when(other.scopeId()).thenReturn(22L);
        when(publications.current(any(), eq(SOURCE), isNull(), eq(""), eq(""), isNull()))
                .thenReturn(new Page<Binding>(1, 9, false).setRecords(List.of(old, other)));
        assertThat(corpus.bindings(SOURCE, trial)).containsExactly(BINDING, 8L);
        verify(versions, never()).requireForQuery(SOURCE, 7L);
        verify(versions).requireForQuery(SOURCE, 8L);

        var candidate = new KnowledgeReleaseCandidatePO();
        candidate.setFingerprint("trial");
        when(candidates.selectById(60L)).thenReturn(candidate);
        var frozen = List.of(BINDING);
        assertThat(corpus.indexes(SOURCE, frozen, trial).get(0).collection()).isEqualTo("trial-index");
        var scoped = corpus.targetedScope(
                SOURCE, frozen, List.of(), Set.of(new QueryTableSelection.Name("biz_a", "deliveries")), trial);
        assertThat(scoped.requiredObjects()).containsExactly("11");
        assertThat(corpus.bases(SOURCE, List.of(new Hit("6", 1, "a")), trial)
                        .get(0)
                        .binding())
                .isSameAs(binding);
        verify(versions, never()).requirePinnedForQuery(SOURCE, BINDING);

        // 来源身份和候选所属来源分别核对。
        assertThatThrownBy(() -> corpus.bindings(SOURCE + 1, trial)).isInstanceOf(QueryFailure.class);
        when(binding.sourceId()).thenReturn(SOURCE + 1);
        assertThatThrownBy(() -> corpus.bindings(SOURCE, trial)).isInstanceOf(QueryFailure.class);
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
        // 恢复暂停版本后，仍需命中第二页的第十个可用发布。
        org.mockito.Mockito.doReturn(latest.get(0)).when(versions).requireForQuery(SOURCE, 16L);
        org.mockito.Mockito.doReturn(latest.get(1)).when(versions).requireForQuery(SOURCE, 15L);
        assertThat(corpus.bindings(SOURCE)).containsExactly(16L, 15L, 14L, 13L, 12L, 11L, 10L, 9L, 8L, 7L);
    }

    /**
     * 即使没有向量命中，也能从授权发布补到明确指定物理对象的正式依据。
     */
    @Test
    void findsAndCompilesOnlyTheRequestedPublishedTable() {
        var scope = corpus.targetedScope(
                SOURCE, List.of(BINDING), List.of(), Set.of(new QueryTableSelection.Name("biz_a", "deliveries")));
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
        var scope = corpus.targetedScope(SOURCE, List.of(BINDING), recalled, Set.of());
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
                        Set.of(new QueryTableSelection.Name("biz_c", "deliveries"))))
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
                        Set.of(new QueryTableSelection.Name("biz_a", "deliveries"))))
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

    /**
     * 历史引用必须精确指向冻结的构建、文档和章节。未命中时只允许回查原片段。
     */
    @Test
    void recoversOnlyExactPublishedFragments() {
        var before = corpus.basis(SOURCE, new Hit("6", 0, "b"));
        var ref = new QueryUsage.KnowledgeRef("6", "verified-build", "4", 1, List.of("QUERY_BASIS"));
        var usage = new QueryUsage(1, List.of(ref), List.of(), List.of(), List.of());
        var pinned = corpus.retainHistory(SOURCE, List.of(BINDING), List.of(before), usage);
        assertThat(pinned).extracting(QueryCorpus.Basis::text).containsExactly("原表正文", "异表正文");
        var combined = usage.withBasis(pinned.get(0), pinned, List.of("old", "old"));
        assertThat(combined.contextRequestIds()).containsExactly("old");
        assertThat(combined.knowledge())
                .extracting(QueryUsage.KnowledgeRef::fragment)
                .containsExactly(1, 0);
        for (var invalid : Arrays.asList(
                null,
                new QueryUsage(1, null, List.of(), List.of(), List.of()),
                new QueryUsage(1, List.of(), List.of(), List.of(), List.of()),
                new QueryUsage(
                        1,
                        List.of(new QueryUsage.KnowledgeRef("6", "verified-build", "5", 1, List.of())),
                        List.of(),
                        List.of(),
                        List.of()),
                new QueryUsage(
                        1,
                        List.of(new QueryUsage.KnowledgeRef("6", "verified-build", "4", 9, List.of())),
                        List.of(),
                        List.of(),
                        List.of()))) {
            assertThatThrownBy(() -> corpus.retainHistory(SOURCE, List.of(BINDING), pinned, invalid))
                    .isInstanceOf(QueryFailure.class);
        }
    }

    /**
     * 相同目标编号不能替代对象、类型、世代和修订匹配。
     */
    @Test
    void refusesMismatchedChunkLineage() {
        for (var ref : List.of(
                evidence(11, "TABLE", 12, 103),
                evidence(21, "COLUMN", 12, 103),
                evidence(11, "COLUMN", 12, 104),
                new Evidence("11", 2, "COLUMN", "12", "103", "12"),
                new Evidence("11", 1, "COLUMN", "12", "103", "99"))) {
            var other = builds.chunks("verified-build").get(0);
            when(builds.chunks("verified-build"))
                    .thenReturn(List.of(other, new Chunk(1, "错误引用", json.write(List.of(ref)), "a")));
            assertThatThrownBy(() -> corpus.basis(SOURCE, new Hit("6", 1, "a"))).isInstanceOf(QueryFailure.class);
        }
        assertThatThrownBy(() -> corpus.basis(SOURCE, new Hit("6", 1, "wrong"))).isInstanceOf(QueryFailure.class);
    }

    /**
     * 目标表补查和片段组装都不能使用已退役、丢失或重建的表。
     */
    @ParameterizedTest
    @ValueSource(strings = {"deleted", "retired", "generation", "column"})
    void checksCatalogIdentityBeforeAssembly(String change) {
        var original = table(11, "biz_a");
        var current = new Entry(
                11,
                "generation".equals(change) ? 2 : 1,
                "retired".equals(change),
                original.observation(),
                "column".equals(change) ? List.of() : original.columns());
        when(catalog.current(source, 11)).thenReturn("deleted".equals(change) ? null : current);
        assertThatThrownBy(() -> corpus.basis(SOURCE, new Hit("6", 1, "a"))).isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() -> corpus.targetedScope(
                        SOURCE,
                        List.of(BINDING),
                        List.of(),
                        Set.of(new QueryTableSelection.Name("biz_a", "deliveries"))))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 历史筛选必须来自同一表世代和同一列修订，只有用于筛选的列才允许继承。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "valid",
                "table",
                "generation",
                "column",
                "revision",
                "role",
                "date",
                "unknown",
                "empty",
                "missing"
            })
    void verifiesPhysicalLineageForInheritedFilters(String change) {
        var basis = corpus.basis(SOURCE, new Hit("6", 1, "a"));
        var field = new Field("deliveries", "route");
        var ref = new QueryUsage.ColumnRef(
                "column".equals(change) ? "7" : "12",
                "revision".equals(change) ? "91" : "12",
                List.of("role".equals(change) ? "SELECT" : "FILTER"));
        var obj = new QueryUsage.ObjectRef(
                "table".equals(change) ? "21" : "11", "generation".equals(change) ? 2 : 1, "11", List.of(ref));
        var usage = new QueryUsage(1, List.of(), List.of(obj), null, List.of());
        var condition = new Condition("unknown".equals(change) ? new Field("other", "route") : field, "甲");
        var plan = new Plan(
                "READY",
                null,
                "6",
                "VALUES",
                null,
                null,
                List.of(field),
                "empty".equals(change) ? null : Collections.singletonList("missing".equals(change) ? null : condition),
                "date".equals(change)
                        ? new TimeSelection(new Field("deliveries", "day"), "DAY", "2026-01-01", "2026-01-01", false)
                        : null);
        if ("valid".equals(change)) {
            assertThat(usage.historicalBasis(basis, plan)).isSameAs(basis);
            assertThat(usage.usedFilter(basis, null)).isFalse();
            assertThat(usage.sameHistoricalScope(new QueryUsage(1, List.of(), List.of(), null, List.of())))
                    .isFalse();
        } else {
            assertThat(usage.historicalBasis(basis, plan)).isNull();
        }
    }

    /**
     * 复合证据不能将同名不同表合并；只有字段而没有表的资料也不能授权投影。
     */
    @Test
    void rejectsDuplicateLogicalNamesAndUnanchoredColumns() {
        var pinned = versions.readPinnedEvidenceForQuery(SOURCE, BINDING);
        var facts = pinned.facts().entrySet().stream().toList();
        assertThatThrownBy(
                        () -> QueryCorpus.assemble(source, pinned.binding(), 0, "", facts, n -> table(n, "schema" + n)))
                .isInstanceOf(QueryFailure.class);
        var isolated = facts.stream()
                .filter(entry -> entry.getKey().kind().equals("COLUMN"))
                .toList();
        var basis = QueryCorpus.assemble(source, pinned.binding(), 0, "", isolated, n -> table(n, "schema"));
        assertThat(basis.labels()).isEmpty();
        isolated.get(0).getValue().setRevisionId("unrelated");
        assertThatThrownBy(
                        () -> QueryCorpus.assemble(source, pinned.binding(), 0, "", isolated, n -> table(n, "schema")))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 历史和命中窗口有相同容量边界，不能为强行命中历史而无限制追加依据。
     */
    @Test
    void boundsHistoricalEvidenceToThePlanningWindow() {
        var binding = versions.requirePinnedForQuery(SOURCE, BINDING);
        var references = new ArrayList<QueryUsage.KnowledgeRef>();
        var bases = new ArrayList<QueryCorpus.Basis>();
        for (int i = 0; i < 9; i++) {
            references.add(new QueryUsage.KnowledgeRef("6", "verified-build", "4", i, List.of("QUERY_BASIS")));
            bases.add(new QueryCorpus.Basis(source, binding, i, "", Map.of(), Map.of(), Map.of(), Map.of()));
        }
        var history = new QueryUsage(1, references, List.of(), List.of(), List.of());
        assertThatThrownBy(() -> corpus.retainHistory(SOURCE, List.of(BINDING), bases, history))
                .hasMessage("RESOURCE_EXCEEDED");
    }

    /**
     * 同名业务标签只展示一次，未确认字段不得从相邻章节补名。
     */
    @Test
    void projectsOnlyCurrentColumnNames() {
        var basis = corpus.basis(SOURCE, new Hit("6", 1, "a"));
        var fact = basis.fact("COLUMN", 12);
        var content = (ObjectNode) fact.getContent();
        content.put("businessName", "线路");
        assertThat(basis.snippet().getTables().get("deliveries").get("route")).doesNotContain("·");
        content.put("businessName", "运输线");
        assertThat(basis.snippet().getTables().get("deliveries").get("route")).startsWith("运输线 · 线路");
    }
}
