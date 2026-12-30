package com.dataocean.module.datasource.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.dto.SourceActionPreviewDTO;
import com.dataocean.module.datasource.entity.dto.SourceConfigurationDTO;
import com.dataocean.module.datasource.entity.po.CollectionTaskPO;
import com.dataocean.module.datasource.entity.po.DatasourcePO;
import com.dataocean.module.datasource.entity.query.CollectionQuery;
import com.dataocean.module.datasource.mapper.CatalogMapper;
import com.dataocean.module.datasource.mapper.CollectionMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper.RevisionRow;
import com.dataocean.module.datasource.service.CollectionRunner;
import com.dataocean.module.datasource.service.DatasourceEvents;
import com.dataocean.module.iam.entity.dto.VersionActionDTO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ReviewService;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 采集命令丢失回包、排队取消、运行中取消和版本冲突的服务边界。
 */
class CollectionCancellationTest {
    /**
     * 来源读锁及当前版本。
     */
    private final DatasourceMapper sources = mock(DatasourceMapper.class);

    /**
     * 任务状态持久化。
     */
    private final CollectionMapper tasks = mock(CollectionMapper.class);

    /**
     * 原命令回看权限。
     */
    private final PermissionService permission = mock(PermissionService.class);

    /**
     * 签名核对。
     */
    private final ReviewService reviews = mock(ReviewService.class);

    /**
     * 写入事务入口。
     */
    private final MutationService commands = mock(MutationService.class);

    /**
     * 成功操作记录。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 确认执行终态。
     */
    private final CollectionRunner runner = mock(CollectionRunner.class);

    /**
     * 实际请求结构。
     */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /**
     * 采集业务服务。
     */
    private final CollectionServiceImpl service = new CollectionServiceImpl(
            sources,
            tasks,
            mock(CatalogMapper.class),
            permission,
            reviews,
            commands,
            audit,
            mock(SecretKeyProvider.class),
            new JsonCodec(mapper),
            mock(DatasourceEvents.class),
            runner);

    /**
     * 原采集任务编号。
     */
    private final String id = "5a61190c-7141-4776-bdb4-493c6b23ec12";

    /**
     * 操作编号。
     */
    private final String command = "e40d337e-02f1-4cd6-a6aa-21f7e3b35512";

    /**
     * 锁前任务。
     */
    private final CollectionTaskPO task = new CollectionTaskPO();

    /**
     * 本次取消申请。
     */
    private final VersionActionDTO input = new VersionActionDTO();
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
     * 以实际版本申请取消，原任务始终保留同一配置和执行代次。
     */
    @BeforeEach
    void prepare() {
        login(7L);
        var source = new DatasourcePO();
        source.setId(9L);
        when(sources.lock(9L)).thenReturn(source);
        when(sources.get(9L)).thenReturn(source);
        var config = new SourceConfigurationDTO();
        config.setDatabaseName("samples");
        config.setDatabaseType("MYSQL");
        when(sources.revision(9L, 8L))
                .thenReturn(new RevisionRow(8L, 1, 2L, config, new RuntimePolicyDTO(), new byte[] {1}));
        task.setId(id);
        task.setVersion(3);
        task.setState("RUNNING");
        task.setSourceId(9L);
        task.setConfigRevisionId(8L);
        task.setActorRef("{}");
        when(tasks.task(eq(id), anyBoolean())).thenReturn(task);
        when(commands.execute(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any()))
                .thenAnswer(call -> call.<Supplier<MutationVO>>getArgument(7).get());
        input.setExpectedVersion(3);
        input.setReviewToken("token");
        input.setReason(" 暂停核查 ");
    }

    /**
     * 运行中的任务只记录意图，只有排队中的请求可立即取消。
     */
    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING"})
    void cancellationWaitsForConfirmationIfAlreadyRunning(String state) {
        task.setState(state);
        var preview = new SourceActionPreviewDTO();
        preview.setAction("CANCEL_COLLECTION");
        preview.setExpectedVersion(3);
        preview.setProposal(mapper.createObjectNode().put("reason", "暂停核查"));
        service.reviewCancel(id, preview);
        when(tasks.requestCancel(id, "暂停核查")).thenAnswer(call -> {
            task.setCancelRequestedAt(LocalDateTime.of(2026, 1, 1, 2, 0));
            task.setExecutionState("STOP_REQUESTED");
            return true;
        });
        doAnswer(call -> {
                    task.setState("CANCELLED");
                    task.setExecutionState("STOPPED");
                    return null;
                })
                .when(runner)
                .terminal(task, "CANCELLED", null, null);

        var detail = service.cancel(id, command, input);

        boolean queued = state.equals("QUEUED");
        assertThat(detail.getState()).isEqualTo(queued ? "CANCELLED" : "RUNNING");
        assertThat(detail.getStopProgress().getExecutionState()).isEqualTo(queued ? "STOPPED" : "STOP_REQUESTED");
        verify(runner, times(queued ? 1 : 0)).terminal(task, "CANCELLED", null, null);
        verify(audit).record(any());
        assertThatThrownBy(() -> service.reviewCancel(id, preview)).hasMessageContaining("正在取消");
    }

    /**
     * 成功提交、版本变化或未实际写入时都不得生成取消成功审计。
     */
    @ParameterizedTest
    @ValueSource(strings = {"版本变化", "已结束", "缺少理由", "写入竞争"})
    void rejectsLostCancellationRace(String cause) {
        switch (cause) {
            case "版本变化" -> task.setVersion(5);
            case "已结束" -> task.setState("SUCCEEDED");
            case "缺少理由" -> input.setReason(" ");
            case "写入竞争" -> when(tasks.requestCancel(id, "暂停核查")).thenReturn(false);
            default -> throw new AssertionError(cause);
        }
        assertThatThrownBy(() -> service.cancel(id, command, input)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(runner, audit);
    }

    /**
     * 按原启动命令回读失败任务既保留错误，也重新检查重试授权。
     */
    @Test
    void commandLookupRechecksPermissionWithoutRestart() {
        var query = new CollectionQuery();
        query.setStartCommandId(command);
        task.setState("FAILED");
        task.setFailureCode("SOURCE_NETWORK");
        task.setParentTaskId("parent");
        when(tasks.byCommand(9L, 7L, command)).thenReturn(null, task);
        assertThat(service.list(9L, query).getTotal()).isZero();
        var found = service.list(9L, query);
        assertThat(found.getItems().get(0).getContent().getFailureCode()).isEqualTo("SOURCE_NETWORK");
        verify(permission).require("collections.retry");
        query.setStartCommandId("bad-id");
        assertThatThrownBy(() -> service.list(9L, query)).hasMessageContaining("格式无效");
        verifyNoInteractions(runner, commands);
    }
}
