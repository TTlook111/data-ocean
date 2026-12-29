package com.dataocean.module.audit.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.entity.dto.AuditFailureDTO;
import com.dataocean.module.audit.entity.dto.AuditWriteDTO;
import com.dataocean.module.audit.entity.po.AuditPO;
import com.dataocean.module.audit.entity.query.AuditQuery;
import com.dataocean.module.audit.entity.vo.AuditSummaryVO;
import com.dataocean.module.audit.mapper.AuditMapper;
import com.dataocean.module.iam.entity.vo.ChangeVO;
import com.dataocean.module.iam.entity.vo.RoleVersionRefVO;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 验证失败审计、历史授权恢复和审批结果按当时的快照回读。
 */
class AuditHistoryRecoveryTest {
    /**
     * 审计持久化边界。
     */
    private final AuditMapper records = mock(AuditMapper.class);

    /**
     * 实际历史快照编解码。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 审计写入与回读。
     */
    private final AuditServiceImpl service = new AuditServiceImpl(records, json);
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
     * 拒绝和服务故障必须可区分，失败审计不构造成功快照。
     */
    @ParameterizedTest
    @CsvSource({"403,REJECTED", "409,REJECTED", "500,FAILED", "503,FAILED"})
    void storesMinimalFailureAndReadsWithoutChangeSummary(int status, String outcome) {
        login(7L);
        service.failure(new AuditFailureDTO("users.create", "user", null, status));
        var stored = saved();
        assertThat(stored.getTargetId()).isEqualTo("not-created");
        assertThat(stored.getActorUserId()).isEqualTo(7L);
        assertThat(stored.getAfterSummary()).isNull();
        var result = service.detail(18L);
        assertThat(result.getOutcome()).isEqualTo(outcome);
        assertThat(result.getReason()).isEqualTo("HTTP " + status);
        assertThat(result.getChanges()).isEmpty();
        assertThat(result.getRoleSnapshots()).isEmpty();
    }

    /**
     * 已批准待联合生效和整组生效保持当次决定，不向当前权限表取最新结论。
     */
    @ParameterizedTest
    @ValueSource(strings = {"APPROVED", "EFFECTIVE"})
    void listsOriginalApprovalAcrossShortLocalDay(String state) {
        login(7L);
        service.record(AuditWriteDTO.builder()
                .actionCode("access-requests.review")
                .targetType("access_request")
                .targetId("3")
                .changes(List.of(new ChangeVO("item", "来源", null, state)))
                .build());
        var stored = saved();
        var page = new Page<AuditPO>(1, 10, 1);
        page.setRecords(List.of(stored));
        var query = new AuditQuery();
        query.setTimeZone("America/New_York");
        query.setFromDate("2026-03-08");
        query.setToDate("2026-03-08");
        // 当地进入夏令时，这一天的 UTC 查询窗口只有 23 小时。
        when(records.page(
                        any(),
                        eq(query),
                        eq(LocalDateTime.of(2026, 3, 8, 5, 0)),
                        eq(LocalDateTime.of(2026, 3, 9, 4, 0))))
                .thenReturn(page);

        assertThat(service.list(query).getItems()).singleElement().satisfies(row -> assertThat(row.getApprovalEffect())
                .isEqualTo(state));
        assertThat(service.detail(18L).getApprovalEffect()).isEqualTo(state);
    }

    /**
     * 非法自然日和结果筛选在访问数据库前返回输入错误。
     */
    @ParameterizedTest
    @CsvSource({
        "2026-01-01,,UTC,SUCCESS",
        "2026-01-02,2026-01-01,UTC,FAILED",
        "2026-02-30,2026-03-02,UTC,REJECTED",
        "2026-01-01,2026-01-02,Unknown/Zone,SUCCESS",
        ",,UTC,INVALID"
    })
    void rejectsInvalidRange(String start, String end, String zone, String outcome) {
        var query = new AuditQuery();
        query.setFromDate(start);
        query.setToDate(end);
        query.setTimeZone(zone);
        query.setOutcome(outcome);
        assertThatThrownBy(() -> service.list(query)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(records);
    }

    /**
     * 从成功操作恢复时优先选择变更前的角色；只有首次分配才需要变更后的依据。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void usesOnlyTargetUsersRecordedRoleVersions(boolean existing) {
        var oldRole = new RoleVersionRefVO("1", 3);
        var newRole = new RoleVersionRefVO("2", 6);
        var row = AuditPO.builder()
                .beforeSummary(existing ? json.write(new AuditSummaryVO(List.of(), List.of(oldRole))) : null)
                .afterSummary(json.write(new AuditSummaryVO(List.of(), List.of(newRole))))
                .build();
        when(records.successfulUserAction(18L, 7L)).thenReturn(row);
        assertThat(service.recoveryRoles(7L, 18L)).containsExactly(existing ? oldRole : newRole);
        assertThatThrownBy(() -> service.recoveryRoles(9L, 18L)).isInstanceOf(BizIllegalException.class);
        row.setBeforeSummary(null);
        row.setAfterSummary(null);
        assertThatThrownBy(() -> service.recoveryRoles(7L, 18L)).hasMessageContaining("没有可恢复");
    }

    /**
     * 查不到指定操作的成功记录时，关键变更必须回滚。
     */
    @Test
    void requiresMatchingAuditForCommit() {
        when(records.recorded(7L, "cmd", "users.enable", "4")).thenReturn(true);
        service.assertRecorded(7L, "cmd", "users.enable", "4");
        assertThatThrownBy(() -> service.assertRecorded(7L, "cmd", "users.enable", "8"))
                .isInstanceOf(IllegalStateException.class);
    }

    /**
     * 用实际写入内容回读，隔离主键分配和数据库时钟。
     */
    private AuditPO saved() {
        var captor = ArgumentCaptor.forClass(AuditPO.class);
        verify(records).insert(captor.capture());
        var row = captor.getValue();
        row.setId(18L);
        row.setOccurredAt(LocalDateTime.of(2026, 3, 8, 9, 0));
        when(records.selectById(18L)).thenReturn(row);
        return row;
    }
}
