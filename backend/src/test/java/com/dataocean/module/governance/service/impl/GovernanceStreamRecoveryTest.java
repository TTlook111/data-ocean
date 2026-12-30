package com.dataocean.module.governance.service.impl;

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
import com.dataocean.module.governance.controller.GovernanceGenerationController;
import com.dataocean.module.governance.service.GovernanceGenerationService;
import com.dataocean.module.governance.service.GovernanceGenerationService.StreamState;
import com.dataocean.module.iam.service.StreamSessionPermission;

import java.time.Clock;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 按当前权限和任务快照处理治理生成失败、重复刷新及订阅关闭。
 */
class GovernanceStreamRecoveryTest {
    /**
     * 真实状态回读边界。
     */
    private final GovernanceGenerationService tasks = mock(GovernanceGenerationService.class);

    /**
     * 重新核对身份和权限。
     */
    private final StreamSessionPermission sessions = mock(StreamSessionPermission.class);

    /**
     * 实际进度订阅。
     */
    private final GovernanceGenerationStream stream =
            new GovernanceGenerationStream(tasks, sessions, Clock.systemUTC());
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
     * 同版本不重复发，权限失效立即停止，部分失败和全部失败均保留确切终态。
     */
    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "PARTIAL_FAILED", "REVOKED"})
    void closesOnlyAfterRecheckingCurrentRights(String outcome) throws Exception {
        login(7L);
        var session = new MockHttpSession();
        var rights = Set.of("governance.view", "governance.suggest");
        when(sessions.require(eq(session.getId()), any(), eq("governance.view")))
                .thenReturn(rights);
        var running = new StreamState("RUNNING", 2);
        when(tasks.streamState(1L, "task", 7L, rights)).thenReturn(running, running, new StreamState(outcome, 3));
        var controller = new GovernanceGenerationController(tasks, stream);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var request = MockMvcRequestBuilders.get("/api/v1/governance/sources/1/generations/task/events")
                .session(session);
        var response = mvc.perform(request).andReturn().getResponse();
        var first = response.getContentAsString();
        assertThat(first).contains("id:task:2", "event:generation.snapshot");
        stream.refresh();
        assertThat(response.getContentAsString()).isEqualTo(first);
        boolean revoked = outcome.equals("REVOKED");
        if (revoked) {
            doThrow(BizIllegalException.denied())
                    .when(sessions)
                    .require(eq(session.getId()), any(), eq("governance.view"));
        }
        stream.refresh();
        stream.refresh();
        verify(tasks, times(revoked ? 2 : 3)).streamState(1L, "task", 7L, rights);
        if (revoked) {
            assertThat(response.getContentAsString()).isEqualTo(first);
        } else {
            assertThat(response.getContentAsString())
                    .containsOnlyOnce("event:generation.updated")
                    .contains(outcome);
            var reconnect = mvc.perform(request).andReturn().getResponse();
            assertThat(reconnect.getContentAsString()).contains("id:task:3", "event:generation.snapshot", outcome);
        }
    }
}
