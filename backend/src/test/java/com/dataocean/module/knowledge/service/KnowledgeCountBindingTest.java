package com.dataocean.module.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceSourceRows;
import com.dataocean.module.datasource.service.GovernanceSourceRows.Count;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.entity.vo.GovernanceCandidateVO.Definition;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestDraftDTO.CountRule;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;

import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 审核和执行都要将关联按对象身份定位到确切主键、明细外键和主表条件。
 */
class KnowledgeCountBindingTest {
    /**
     * 当期结构。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 权威治理修订。
     */
    private final GovernanceKnowledgeService governance = mock(GovernanceKnowledgeService.class);

    /**
     * 计数执行边界。
     */
    private final GovernanceSourceRows rows = mock(GovernanceSourceRows.class);

    /**
     * 由治理核实关联适用性。
     */
    private final DefinitionReview review = mock(DefinitionReview.class);

    /**
     * 按真实契约读取定义。
     */
    private final JsonMapper json = JsonMapper.builder().build();

    /**
     * 本轮冻结的来源。
     */
    private final Source source = mock(Source.class);

    /**
     * 选择站点的已确认计数规则。
     */
    private final CountRule request = new CountRule();

    /**
     * 生产引用校验和只读参数生成。
     */
    private final KnowledgeValidationQuery query =
            new KnowledgeValidationQuery(catalog, governance, rows, new JsonCodec(json), review);

    /**
     * 主表。
     */
    private final ObjectRef stations = new ObjectRef("db", "lab", "stations", "TABLE", null, "one", null);

    /**
     * 明细表。
     */
    private final ObjectRef samples = new ObjectRef("db", "lab", "samples", "TABLE", null, "two", null);
    /**
     * 构造有主键的站点与多次观测，按站点去重，不能退化成明细行数。
     */
    @BeforeEach
    void prepare() {
        when(source.id()).thenReturn(1L);
        request.setCategoryId("4");
        request.setCategoryValue("北区");
        request.setMetricId("10");
        request.setRelationId("11");
        when(review.inspect(any(Definition.class))).thenReturn(new DefinitionReview.Decision(true, List.of()));
        structure(
                2L,
                stations,
                List.of(
                        new Column(4L, 9L, "region", "varchar", false, null, 1),
                        new Column(5L, 9L, "id", "int", false, null, 2)));
        structure(3L, samples, List.of(new Column(6L, 9L, "station_id", "int", false, null, 1)));
        metric("COUNT(DISTINCT lab.stations.id)");
        relation("5", "6");
    }

    /**
     * 将两端的结构列和版本固定在独立对象上。
     */
    private void structure(long id, ObjectRef object, List<Column> columns) {
        var shape = new Structure(
                object, List.of(), List.of(new Key("primary", "id", 1, null, null, true)), List.of(), List.of());
        var observation = new Observation(90 + id, 80L, id, 9L, null, null, null, shape, null);
        when(catalog.current(source, id)).thenReturn(new Entry(id, 1, false, observation, columns));
    }

    /**
     * 双向选择关联时，筛选所在对象才是计数主表。
     */
    private void relation(String left, String right) {
        var content = json.readTree(
                """
            {"defaultMetric":false,"pairs":[{"left":"%s","right":"%s"}],"relationWindow":{"mode":"NONE"}}
            """
                        .formatted(left, right));
        when(governance.require(source, new GovernanceTarget(1L, 2L, "RELATION", 11L)))
                .thenReturn(new GovernanceFactVO(null, "8", 1, "9", "观测归属", content, List.of()));
    }

    /**
     * 计数指标声明其全部引用，不使用列名补全缺失引用。
     */
    private void metric(String formula) {
        var content = json.readTree(
                """
           {"defaultMetric":false,"fields":["4","5","6"],"rule":"%s","metricRules":{"dateMode":"NONE","unitMode":"NONE","fixedFilters":[]}}
           """
                        .formatted(formula));
        when(governance.require(source, new GovernanceTarget(1L, 2L, "METRIC", 10L)))
                .thenReturn(new GovernanceFactVO(null, "8", 1, "9", "站点数", content, List.of()));
    }

    /**
     * 改变单一引用的来源或代次，用相同编号检验错误绑定。
     */
    private List<Reference> evidence(long owner, int generation, long version) {
        return List.of(
                new Reference(0, owner, 2, generation, "COLUMN", 4, 8, version, true, "区域"),
                new Reference(0, 1, 2, 1, "COLUMN", 5, 8, 9, true, "站点编号"),
                new Reference(0, 1, 3, 1, "COLUMN", 6, 8, 9, true, "所属站点"),
                new Reference(0, 1, 2, 1, "METRIC", 10, 8, 9, true, "站点数"),
                new Reference(0, 1, 2, 1, "RELATION", 11, 8, 9, true, "观测归属"));
    }

    /**
     * 合法双向引用均产生相同的参数绑定，结果为零也正常保留。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void countsStablePrimaryKey(boolean reversed) throws SQLException {
        if (reversed) relation("6", "5");
        var expected = new Count(0, "verified");
        when(rows.countDistinct(source, stations, "id", samples, "station_id", "region", "北区"))
                .thenReturn(expected);
        query.verify(source, evidence(1, 1, 9), request);
        verifyNoInteractions(rows);
        assertThat(query.execute(source, evidence(1, 1, 9), request)).isEqualTo(expected);
    }

    /**
     * 只要身份、结构或计算字段不一致，两条入口都应在 SQL 派发前拒绝。
     */
    @ParameterizedTest
    @ValueSource(strings = {"其他来源", "历史世代", "字段修订", "另列计数", "缺少引用", "同表关系"})
    void invalidReferencesNeverReachJdbc(String problem) {
        var refs = evidence(
                "其他来源".equals(problem) ? 2 : 1, "历史世代".equals(problem) ? 2 : 1, "字段修订".equals(problem) ? 10 : 9);
        if ("另列计数".equals(problem)) metric("COUNT(DISTINCT lab.stations.region)");
        if ("缺少引用".equals(problem)) request.setRelationId("99");
        if ("同表关系".equals(problem)) relation("4", "5");
        assertThatThrownBy(() -> query.verify(source, refs, request)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> query.execute(source, refs, request)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(rows);
    }
}
