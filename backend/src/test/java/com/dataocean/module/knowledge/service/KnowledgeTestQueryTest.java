package com.dataocean.module.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataocean.infrastructure.persistence.MapperTestConfiguration;
import com.dataocean.module.knowledge.entity.query.KnowledgeTestQuery;
import com.dataocean.module.knowledge.mapper.KnowledgeTestMapper;

import java.util.List;
import java.util.Map;

import jakarta.validation.Validation;

import org.junit.jupiter.api.Test;

/**
 * 核对标准题查询契约及正式映射，避免只过滤一页或让状态与详情分歧。
 */
class KnowledgeTestQueryTest {

    /**
     * 关键字长度按题目上限校验，未指定状态和三种可见状态均可查询。
     */
    @Test
    void validatesQuestionAndState() {
        var query = new KnowledgeTestQuery();
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            // 非法状态不应悄悄退回全部题目。
            var validator = factory.getValidator();
            assertThat(validator.validate(query)).isEmpty();
            query.setKeyword("题".repeat(300));
            for (String state : List.of("REVIEW", "REVIEWED", "DRAFT")) {
                // 使用与展示状态相同的编码。
                query.setState(state);
                assertThat(validator.validate(query)).isEmpty();
            }
            query.setState("PUBLISHED");
            assertThat(validator.validate(query)).hasSize(1);
            query.setKeyword("题".repeat(301));
            assertThat(validator.validate(query)).hasSize(2);
        }
    }

    /**
     * 正式 SQL 始终限定来源，题干多词和文档、状态共同生效，通配符只能按字面搜索。
     */
    @Test
    void filtersWithinSourceBeforePagination() {
        var configuration = new MapperTestConfiguration();
        configuration.addMapper(KnowledgeTestMapper.class);
        String mapper = KnowledgeTestMapper.class.getName();
        var list = configuration.getMappedStatement(mapper + ".list");
        var query = new KnowledgeTestQuery();
        query.setKeyword("  ＡＢＣ　库存_%!  ");
        query.setState("REVIEW");
        assertThat(query.getKeywordTerms()).containsExactly("%abc%", "%库存!_!%!!%");

        // 全部条件都用绑定参数，排序仍以稳定题号为准。
        var filtered = list.getBoundSql(Map.of("source", 3L, "document", 12L, "q", query));
        assertThat(filtered.getSql())
                .contains("t.source_id=?", "t.document_id=?", "ORDER BY t.id DESC")
                .containsPattern("END\\s*=\\s*\\?")
                .doesNotContain("库存");
        assertThat(filtered.getSql().split("LIKE \\? ESCAPE '!'", -1)).hasSize(3);
        assertThat(filtered.getParameterMappings()).hasSize(5);

        // 跨页核对单题时，题号不能取代原有的来源、文档、状态或题干条件。
        var located = list.getBoundSql(Map.of("source", 3L, "document", 12L, "testId", 11L, "q", query));
        assertThat(located.getSql()).contains("t.source_id=?", "t.document_id=?", "AND t.id=?", "LIKE", "END");
        assertThat(located.getParameterMappings())
                .extracting(mapping -> mapping.getProperty())
                .containsSubsequence("source", "document", "testId", "q.state");

        // 撤销确认后也必须归入待复核，草稿优先于文档失效判断。
        String all = list.getBoundSql(Map.of("source", 3L, "q", new KnowledgeTestQuery()))
                .getSql();
        String detail = configuration
                .getMappedStatement(mapper + ".get")
                .getBoundSql(Map.of("source", 3L, "id", 11L))
                .getSql();
        for (String sql : List.of(all, detail)) {
            // 列表和详情投影一致，未筛选时没有额外的文档或题干限制。
            assertThat(sql)
                    .contains(
                            "t.source_id=?",
                            "t.reviewed_revision_id IS NULL",
                            "t.reviewed_revision_id <> t.head_revision_id",
                            "THEN 'DRAFT'",
                            "d.confirmed_revision_id = r.document_revision_id THEN 'REVIEWED'",
                            "ELSE 'REVIEW' END")
                    .doesNotContain("LIKE", "AND t.document_id=?");
        }
    }
}
