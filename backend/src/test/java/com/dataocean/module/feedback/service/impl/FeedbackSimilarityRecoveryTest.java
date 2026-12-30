package com.dataocean.module.feedback.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.entity.vo.AccessSourceOptionVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Issue;
import com.dataocean.module.feedback.mapper.FeedbackMapper.MergeQuestion;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.model.service.ModelInvocation;
import com.dataocean.module.model.service.ModelRegistry;
import com.dataocean.module.query.entity.vo.FeedbackQuestionVO;
import com.dataocean.module.query.service.QueryService;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.match.MockRestRequestMatchers;
import org.springframework.test.web.client.response.MockRestResponseCreators;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/**
 * 通过模拟 HTTP 响应验证相似事项排序协议和返回前的权限复核。
 */
class FeedbackSimilarityRecoveryTest {
    /**
     * 具备追溯依据的事项。
     */
    private final FeedbackMapper issues = mock(FeedbackMapper.class);

    /**
     * 按原回答规则核查可回看内容。
     */
    private final QueryService queries = mock(QueryService.class);

    /**
     * 当前访问范围。
     */
    private final AccessScopeService access = mock(AccessScopeService.class);

    /**
     * 已分配的模型修订。
     */
    private final ModelRegistry models = mock(ModelRegistry.class);

    /**
     * 模型调用前后的两次读取。
     */
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);

    /**
     * 同一来源内可见的证据。
     */
    private final AccessScopeVO scope = new AccessScopeVO(new AccessSourceOptionVO("8", "来源"), List.of(), List.of());

    /**
     * 仅在测试内绑定 HTTP 请求。
     */
    private final RestClient.Builder builder = RestClient.builder();

    /**
     * 在本地返回模型协议结果。
     */
    private final MockRestServiceServer server =
            MockRestServiceServer.bindTo(builder).build();
    /**
     * 可选的内部模型客户端。
     */
    private final ObjectProvider<RestClient> clients = mock();

    /**
     * 使用实际的请求、排序和二次核实逻辑。
     */
    private final FeedbackSimilarityServiceImpl service = new FeedbackSimilarityServiceImpl(
            issues,
            mock(PermissionService.class),
            access,
            queries,
            mock(AuthorizationGuard.class),
            models,
            clients,
            new TransactionTemplate(manager));

    /**
     * 以指定平台用户执行，方法结束后清理线程上下文。
     */
    void login(long id) {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        new IamPrincipal(id, 1L, "user" + id, "办理人"), null, List.of()));
    }

    /**
     * 避免身份泄漏到其他用例。
     */
    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }
    /**
     * 三个候选中只有同源、可回看的两项允许送入模型。
     */
    @BeforeEach
    void prepare() {
        login(7L);
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(access.findSource(7L, 8L)).thenReturn(Optional.of(scope));
        when(issues.issue(1L)).thenReturn(issue(1L, 8L));
        when(issues.similarityCandidates(8L, 1L)).thenReturn(List.of(issue(2L, 8L), issue(3L, 9L), issue(4L, 8L)));
        when(queries.feedbackRuleSignature(scope)).thenReturn("current");
        when(queries.canReplayFeedback(anyString(), eq(scope))).thenReturn(true);
        when(queries.feedbackQuestion(anyString(), eq(scope))).thenAnswer(call -> {
            var question = new FeedbackQuestionVO();
            question.setQuestion("request-" + call.getArgument(0));
            return question;
        });
        var time = LocalDateTime.of(2026, 1, 2, 3, 4);
        when(issues.mergeQuestions(List.of(2L, 4L), 8L, "current"))
                .thenReturn(List.of(new MergeQuestion(2L, "问题一", "甲", time), new MergeQuestion(4L, "问题二", "乙", time)));
        when(queries.feedbackText(eq(scope), anyString())).thenAnswer(call -> call.getArgument(1));
        when(clients.getIfAvailable()).thenReturn(builder.build());
        when(models.activeBinding(ModelRegistry.FEEDBACK_SIMILARITY)).thenReturn(9L);
        when(models.invocation(9L, 15)).thenReturn(new ModelInvocation("9", "test", "local", "example", 15, null));
    }

    /**
     * 只构造核查候选所需的同源和状态事实。
     */
    private Issue issue(long id, long source) {
        return new Issue(
                id,
                source,
                "来源",
                "USER_DISLIKE",
                Long.toString(id),
                "PENDING_ASSIGNMENT",
                null,
                null,
                1,
                null,
                null,
                null,
                null,
                null,
                "摘要",
                1,
                null,
                0,
                false);
    }

    /**
     * 对相同的候选序号按模型返回顺序交付，只使用用户可见的预览文本。
     */
    @Test
    void projectsOnlyReviewedCandidatesInReturnedOrder() {
        respond("{\"order\":[1,0]}");
        var result = service.find("1");
        assertThat(result).extracting(row -> row.question()).containsExactly("问题二", "问题一");
        verify(queries, never()).feedbackQuestion("3", scope);
        server.verify();
    }

    /**
     * 不完整、重复、越界和空序号都不能被当作可用排名。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"order\":[0,0]}",
                "{\"order\":[2]}",
                "{\"order\":[-1]}",
                "{\"order\":[null]}",
                "{\"order\":[\"0\"]}",
                "{\"order\":[0.1]}",
                "{\"order\":[1],\"order\":[0]}",
                "{\"order\":[1],\"extra\":true}"
            })
    void rejectsInvalidRanking(String response) {
        respond(response);
        assertThatThrownBy(() -> service.find("1"))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("结果无效");
        server.verify();
    }

    /**
     * 服务不可用或返回前候选集合改变时，不交付旧结果。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusesObsoleteOrUnavailableRanking(boolean changed) {
        if (changed) {
            when(issues.similarityCandidates(8L, 1L))
                    .thenReturn(List.of(issue(2L, 8L), issue(4L, 8L)))
                    .thenReturn(List.of());
            respond("{\"order\":[0]}");
        } else {
            server.expect(MockRestRequestMatchers.requestTo("/internal/v1/feedback/similarity"))
                    .andRespond(MockRestResponseCreators.withServerError());
        }
        assertThatThrownBy(() -> service.find("1")).isInstanceOf(BizIllegalException.class);
        server.verify();
    }

    /**
     * 原问已不可回看时应在读取模型配置前拒绝调用。
     */
    @Test
    void refusesHiddenQuestionBeforeCallingModel() {
        when(queries.canReplayFeedback("1", scope)).thenReturn(false);
        assertThatThrownBy(() -> service.find("1")).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(models);
        server.verify();
    }

    /**
     * 返回固定的协议载荷，无外部模型调用。
     */
    private void respond(String body) {
        server.expect(MockRestRequestMatchers.requestTo("/internal/v1/feedback/similarity"))
                .andRespond(MockRestResponseCreators.withSuccess(body, MediaType.APPLICATION_JSON));
    }
}
