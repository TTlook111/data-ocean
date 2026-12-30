package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.iam.service.StreamSessionPermission;
import com.dataocean.module.knowledge.controller.KnowledgeReleaseController;
import com.dataocean.module.knowledge.service.KnowledgeBuildService;
import com.dataocean.module.knowledge.service.KnowledgeBuildWire.Progress;
import com.dataocean.module.knowledge.service.KnowledgeReleaseService;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 构建进度的版本去重、失败终止和刷新权限保护。
 */
class KnowledgeStreamRecoveryTest {
    /**
     * 候选持久化状态。
     */
    private final KnowledgeBuildService builds = mock(KnowledgeBuildService.class);

    /**
     * 订阅身份复核。
     */
    private final StreamSessionPermission permissions = mock(StreamSessionPermission.class);

    /**
     * 构建状态流。
     */
    private final KnowledgeBuildStream stream = new KnowledgeBuildStream(builds, permissions);

    /**
     * 当前订阅会话。
     */
    private final MockHttpSession session = new MockHttpSession();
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
     * 初次与恢复连接均读取当前状态；没有新进度时不能重复发送。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stopsStreamingAfterFailureOrRevocation(boolean revoked) throws Exception {
        login(7L);
        var initial = new Progress("build", 4, "BUILDING", "RUNNING");
        var failed = new Progress("build", 5, "BUILD_FAILED", "FAILED");
        when(builds.progress(1L, 8L)).thenReturn(initial, initial, failed);
        var controller = new KnowledgeReleaseController(mock(KnowledgeReleaseService.class), builds, stream);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var request = MockMvcRequestBuilders.get("/api/v1/knowledge/sources/1/releases/8/events")
                .session(session);
        var response = mvc.perform(request).andReturn().getResponse();
        var first = response.getContentAsString();
        assertThat(first).contains("id:build:4:RUNNING", "event:knowledge-build.updated");
        stream.refresh();
        assertThat(response.getContentAsString()).isEqualTo(first);
        if (revoked) {
            // 启动时允许订阅，之后回收页面资格。
            doThrow(BizIllegalException.denied())
                    .when(permissions)
                    .require(eq(session.getId()), any(), eq("releases.view"));
        }
        stream.refresh();
        stream.refresh();
        verify(builds, times(revoked ? 2 : 3)).progress(1L, 8L);
        if (revoked) {
            assertThat(response.getContentAsString()).isEqualTo(first);
        } else {
            assertThat(response.getContentAsString()).containsOnlyOnce("id:build:5:FAILED");
            var reconnect = mvc.perform(request).andReturn().getResponse();
            assertThat(reconnect.getContentAsString()).contains("BUILD_FAILED").doesNotContain("RUNNING");
            stream.refresh();
            verify(builds, times(4)).progress(1L, 8L);
        }
    }
}
