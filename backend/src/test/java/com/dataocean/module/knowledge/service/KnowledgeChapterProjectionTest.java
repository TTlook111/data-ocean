package com.dataocean.module.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Section;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

/**
 * 以真实 HTTP 编解码验证正文与召回文本隔离，以及内部核对异常的发布阻断。
 */
class KnowledgeChapterProjectionTest {

    /**
     * Python 只回传该节正式正文、确认决定及检索文本。
     */
    private static final String RECEIPT =
            """
            {"title":"站点","body":"站点编号","consistent":true,"searchText":"站号"}
            """.strip();

    /**
     * 页面保存的备注不可进入核对请求。
     */
    private final Section original = new Section("站点", "站点编号", "内部编辑意见");

    /**
     * 授权来源由平台提供。
     */
    private final Source source = mock(Source.class);

    /**
     * 主动依据与补充依赖需要分开标记。
     */
    private final Reference primary = new Reference(0, 5, 1, 1, "COLUMN", 2, 20, 1, true, "站点");

    /**
     * 仅隔离原有读取，实际执行分节和正文检查。
     */
    private final KnowledgeReferences references = mock(KnowledgeReferences.class);

    /**
     * 确认时不得从邻节借用口径，发现不一致须定位第一处且不改手稿。
     */
    @Test
    void separatesSectionsAndKeepsEditorNotesLocal() {
        var secondary = new Reference(0, 5, 1, 1, "TABLE", 1, 10, 1, false, "站点表");
        var next = new Reference(1, 5, 1, 1, "COLUMN", 3, 30, 1, true, "时间");
        var refs = List.of(primary, next, secondary);
        var sections = List.of(original, new Section("时间", "旧说明"));
        var service = service(HttpStatus.OK, "[" + RECEIPT + "," + RECEIPT.replace("true", "false") + "]");
        when(references.readVerified(source, refs))
                .thenReturn(Map.of(primary, fact("20"), secondary, fact("10"), next, fact("30")));
        var preview = service.review(source, sections, refs);
        assertThat(preview.get(0).searchText()).isEqualTo("站号");
        assertThat(preview.get(1).consistent()).isFalse();
        assertThatThrownBy(() -> service.requireConsistent(source, sections, refs))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("第 2 节");
        assertThat(original.getEditorNote()).isEqualTo("内部编辑意见");
        assertThat(sections.get(1).getBody()).isEqualTo("旧说明");
    }

    /**
     * 未选择的依赖不能自动变为该章选定的治理依据。
     */
    @Test
    void rejectsMissingSelectionOrWorker() {
        var beans = new DefaultListableBeanFactory();
        var service = new KnowledgeChapterProjection(references, beans.getBeanProvider(RestClient.class));
        assertThatThrownBy(() -> service.review(source, List.of(original), List.of()))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("第 1 节");
        when(references.readVerified(source, List.of(primary))).thenReturn(Map.of(primary, fact("20")));
        assertThatThrownBy(() -> service.review(source, List.of(original), List.of(primary)))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("未启用");
    }

    /**
     * 确认通过只能依赖完整、同序且类型严格的单次回执。
     */
    @Test
    void returnsConfirmedProjection() {
        var verified = service(HttpStatus.OK, "[" + RECEIPT + "]")
                .requireConsistent(source, List.of(original), List.of(primary));
        assertThat(verified).containsExactly(new KnowledgeChapterProjection.Projection("站点", "站点编号", true, "站号"));
    }

    /**
     * 缺失、重复、额外字段和宽松类型都不能取得正文确认。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "null",
                "[]",
                "[null]",
                "[{}]",
                "[{\"title\":1,\"body\":\"正文\",\"consistent\":true,\"searchText\":\"正文\"}]"
            })
    void rejectsMalformedReply(String body) {
        assertThatThrownBy(() -> service(HttpStatus.OK, body).review(source, List.of(original), List.of(primary)))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 只有明确布尔真且没有附加内容的决定可以确认。
     */
    @ParameterizedTest
    @ValueSource(strings = {"false", "null", "\"true\"", "true,\"consistent\":true", "true,\"other\":3"})
    void rejectsUnverifiedDecision(String value) {
        var body = "[" + RECEIPT.replace("true", value) + "]";
        assertThatThrownBy(() ->
                        service(HttpStatus.OK, body).requireConsistent(source, List.of(original), List.of(primary)))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 空白或截断的回执无法进入发布和召回。
     */
    @Test
    void enforcesAllTextBounds() {
        for (var text : List.of(" ", "长".repeat(8193))) {
            // 每个字段独立校验，防止标题、正文和检索文案混用。
            for (var field : List.of("站点编号", "站点", "站号")) {
                var body = "[" + RECEIPT.replace("\"" + field + "\"", "\"" + text + "\"") + "]";
                assertThatThrownBy(
                                () -> service(HttpStatus.OK, body).review(source, List.of(original), List.of(primary)))
                        .isInstanceOf(BizIllegalException.class);
            }
        }
    }

    /**
     * 服务端异常不能把内部资料退回页面，输入错误需要保留修复方向。
     */
    @ParameterizedTest
    @ValueSource(ints = {422, 403, 503})
    void redactsServiceFailures(int code) {
        assertThatThrownBy(() -> service(HttpStatus.valueOf(code), "private")
                        .review(source, List.of(original), List.of(primary)))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining(code == 422 ? "治理依据" : "暂不可用")
                .hasMessageNotContaining("private");
    }

    /**
     * 仅修订身份不同，校验实际发出的章节归属。
     */
    private GovernanceFactVO fact(String revision) {
        return new GovernanceFactVO(null, revision, 1, "1", "站点", null, List.of());
    }

    /**
     * 截获本地请求并走真实响应转换，测试期间不外发资料。
     */
    private KnowledgeChapterProjection service(HttpStatus status, String response) {
        when(references.readVerified(source, List.of(primary))).thenReturn(Map.of(primary, fact("20")));
        var beans = new DefaultListableBeanFactory();
        var client = RestClient.builder()
                .baseUrl("http://127.0.0.1")
                .requestInterceptor((request, body, execution) -> {
                    // 原文和治理依据按节编号，人工备注不进入内部服务。
                    assertThat(request.getURI().getPath()).isEqualTo("/internal/v1/knowledge/chapter-review");
                    assertThat(new String(body, StandardCharsets.UTF_8)).doesNotContain("editorNote", "内部编辑意见");
                    var jobs = JsonMapper.builder().build().readTree(body);
                    assertThat(jobs.at("/0/facts/0/fact/revisionId").asString()).isEqualTo("20");
                    if (jobs.size() == 2) {
                        // 每一节只使用自身依据，序号独立从一开始。
                        assertThat(jobs.at("/0/facts").size()).isEqualTo(2);
                        assertThat(jobs.at("/0/facts/1/fact/revisionId").asString())
                                .isEqualTo("10");
                        assertThat(jobs.at("/0/facts/1/selected").asBoolean()).isFalse();
                        assertThat(jobs.at("/1/facts/0/fact/revisionId").asString())
                                .isEqualTo("30");
                        assertThat(jobs.at("/1/facts/0/number").asInt()).isOne();
                    }
                    var result = new MockClientHttpResponse(response.getBytes(StandardCharsets.UTF_8), status);
                    result.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return result;
                })
                .build();
        beans.registerSingleton("client", client);
        return new KnowledgeChapterProjection(references, beans.getBeanProvider(RestClient.class));
    }
}
