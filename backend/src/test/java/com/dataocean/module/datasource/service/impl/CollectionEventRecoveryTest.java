package com.dataocean.module.datasource.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.datasource.controller.CollectionController;
import com.dataocean.module.datasource.entity.vo.CollectionDetailVO;
import com.dataocean.module.iam.service.StreamSessionPermission;

import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 验证采集流重连按执行代次发快照、确认中止前保留真实状态以及失权断开。
 */
class CollectionEventRecoveryTest {
    /**
     * 持久化任务快照。
     */
    private final CollectionServiceImpl collections = mock(CollectionServiceImpl.class);

    /**
     * 真实订阅身份核验。
     */
    private final StreamSessionPermission sessions = mock(StreamSessionPermission.class);

    /**
     * 周期刷新中的会话和任务状态。
     */
    private final CollectionEventStream stream = new CollectionEventStream(sessions, collections, Clock.systemUTC());

    /**
     * 会话在中途可能失效。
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
     * 使用实际控制器和 SSE 编码器观察流内容，不访问订阅表内部状态。
     */
    private MvcResult open(CollectionDetailVO initial) throws Exception {
        login(7L);
        when(collections.detail("t")).thenReturn(initial);
        var controller = new CollectionController(
                collections, mock(SourceManagement.class), mock(CredentialMaintenance.class), stream);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        return mvc.perform(MockMvcRequestBuilders.get("/api/v1/collection-tasks/t/events")
                        .session(session))
                .andReturn();
    }

    /**
     * 构造实际任务状态，不将取消意图等同于停止证明。
     */
    private CollectionDetailVO snapshot(String epoch, int version, String state) {
        var result = new CollectionDetailVO();
        result.setTaskId("t");
        result.setStreamEpoch(epoch);
        result.setState(state);
        result.setVersion(version);
        return result;
    }

    /**
     * 同一版本不重发，换执行代次即使编号相同仍重发快照，终态只发一次。
     */
    @Test
    void streamsEachChangeAndReplacesSnapshotAfterTakeover() throws Exception {
        var initial = snapshot("old", 1, "RUNNING");
        var running = snapshot("old", 2, "RUNNING");
        var stopping = snapshot("old", 3, "RUNNING");
        stopping.setExecutionState("UNKNOWN");
        stopping.setStopProgress(new CollectionDetailVO.StopProgress());
        var recovered = snapshot("new", 3, "RUNNING");
        var cancelled = snapshot("new", 4, "CANCELLED");
        when(collections.streamSnapshot("t")).thenReturn(initial, running, stopping, recovered, cancelled);
        var response = open(initial).getResponse();
        var first = response.getContentAsString();
        assertThat(first).contains("event:collection.snapshot", "id:old:1");
        stream.refresh();
        assertThat(response.getContentAsString()).isEqualTo(first);
        stream.refresh();
        assertThat(response.getContentAsString()).contains("event:collection.progress", "id:old:2");
        stream.refresh();
        assertThat(response.getContentAsString())
                .contains("event:task.cancellation", "VERIFYING")
                .doesNotContain("collection.finished");
        stream.refresh();
        assertThat(response.getContentAsString()
                        .substring(response.getContentAsString().indexOf("id:new:3")))
                .contains("event:collection.snapshot");
        stream.refresh();
        stream.refresh();
        assertThat(response.getContentAsString())
                .containsOnlyOnce("event:collection.finished")
                .contains("CANCELLED");
        verify(collections, times(5)).streamSnapshot("t");
    }

    /**
     * 会话撤销时立即停止后续读取，重新连接必须重新通过详情核权。
     */
    @Test
    void endsRevokedSubscriptionWithoutReadingAnotherSnapshot() throws Exception {
        var response = open(snapshot("first", 2, "RUNNING")).getResponse();
        doThrow(BizIllegalException.denied())
                .when(sessions)
                .require(eq(session.getId()), any(), eq("collections.view"));
        stream.refresh();
        stream.refresh();
        verify(sessions).require(eq(session.getId()), any(), eq("collections.view"));
        verify(collections, never()).streamSnapshot(any());
        assertThat(response.getContentAsString()).containsOnlyOnce("event:collection.snapshot");
        var reconnect = open(snapshot("latest", 7, "SUCCEEDED")).getResponse();
        assertThat(reconnect.getContentAsString()).contains("id:latest:7", "SUCCEEDED");
        stream.refresh();
        verify(collections, times(2)).detail("t");
        verify(collections, never()).streamSnapshot(any());
    }
}
