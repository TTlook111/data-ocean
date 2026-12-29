package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.module.knowledge.entity.dto.KnowledgeVersionRestoreDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeWithdrawalDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeWithdrawalVO.Member;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper.Run;
import com.dataocean.module.knowledge.mapper.KnowledgeVersionPauseMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeVersionPauseMapper.Pause;
import com.dataocean.module.knowledge.mapper.KnowledgeWithdrawalMapper;
import com.dataocean.module.knowledge.service.KnowledgeReleasePreflight;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * 撤下按引用最短距离一次处理。恢复则绑定原暂停、原代次与本次核实。
 */
class KnowledgeControlTest extends KnowledgeReleaseFixture {

    /**
     * 仅替换持久化与外部依赖。
     */
    private final KnowledgeWithdrawals withdrawal = new KnowledgeWithdrawals(
            catalog, bindings, withdrawals, versionUse, reviews, commands, permissions, audit, outbox, json, progress);

    /**
     * 暂停与恢复身份分开维护。
     */
    private final KnowledgeVersionPauseMapper pauses = mock(KnowledgeVersionPauseMapper.class);

    /**
     * 独立的恢复验证轮次。
     */
    private final KnowledgeValidationMapper runs = mock(KnowledgeValidationMapper.class);

    /**
     * 待恢复的审核题集。
     */
    private final KnowledgeReleasePreflight preflight = mock(KnowledgeReleasePreflight.class);

    /**
     * 保留读写与状态切换的真实顺序。
     */
    private final KnowledgeRecoveryServiceImpl recovery = new KnowledgeRecoveryServiceImpl(
            runs, pauses, bindings, versionUse, progress, indexes, builds, catalog, preflight, validations, commands);

    /**
     * 文档间存在多条路径且共享依赖时，撤下只沿反向引用传播。
     */
    @Test
    void withdrawsExactlyTheTransitiveReferrersAtMinimumDepth() {
        var root = binding(40, 10, null, 40L, true);
        var left = binding(41, 11, null, 41L, true);
        var right = binding(42, 12, null, 42L, true);
        var last = binding(43, 13, null, 43L, true);
        when(versionUse.current(1, 40)).thenReturn(root);
        when(bindings.referrers(1, 10)).thenReturn(List.of(left, right));
        when(bindings.referrers(1, 11)).thenReturn(List.of(right, last));
        when(bindings.referrers(1, 12)).thenReturn(List.of(last));
        var preview = withdrawal.preview(1, 40);
        assertThat(preview.members()).extracting(Member::bindingId).containsExactly("40", "41", "42", "43");
        assertThat(preview.members()).extracting(Member::depth).containsExactly(0, 1, 1, 2);

        var input = new KnowledgeWithdrawalDTO();
        input.setReviewToken(preview.reviewToken());
        input.setReason("  纠正来源范围  ");
        var id = Long.parseLong(withdrawal.withdraw(1, 40, command, input).getTargetId());
        verify(withdrawals).create(id, 1, 40, "纠正来源范围", 7, command);
        verify(withdrawals, times(4)).add(eq(id), anyLong(), anyInt());
        verify(withdrawals).add(id, 42, 1);
        verify(withdrawals).add(id, 43, 2);
        verify(progress).refresh(1);
        verify(outbox).append(any());
        when(withdrawals.forBinding(1, 43)).thenReturn(new KnowledgeWithdrawalMapper.Batch(id, "纠正来源范围", 7, now));
        when(withdrawals.members(id)).thenReturn(List.of(new KnowledgeWithdrawalMapper.Member(43, "文档13", 2, 2)));
        assertThat(withdrawal.history(1, 43).members())
                .containsExactly(preview.members().get(3));
    }

    /**
     * 未核实引用方和发生变化的撤下范围都需重新核对。
     */
    @Test
    void refusesUnverifiedOrChangedWithdrawalScope() {
        var root = binding(40, 10, null, 40L, true);
        when(versionUse.current(1, 40)).thenReturn(root);
        var unverified = binding(41, 11, null, 41L, false);
        when(bindings.referrers(1, 10)).thenReturn(List.of(unverified)).thenReturn(List.of());
        assertThatThrownBy(() -> withdrawal.preview(1, 40))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("待核实");
        var input = new KnowledgeWithdrawalDTO();
        input.setReviewToken("expired");
        doThrow(new BizIllegalException(ErrorCode.REVIEW_STALE, "过期"))
                .when(reviews)
                .verify(anyString(), anyString(), isNull(), any(), eq("expired"));
        assertThatThrownBy(() -> withdrawal.withdraw(1, 40, command, input))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("撤下范围");
        verifyNoInteractions(withdrawals, progress, audit, outbox);
    }

    /**
     * 恢复验证独立受理，有效的原运行不能被重试覆盖，成功也不能自行解除暂停。
     */
    @Test
    void linksRecoveryToTheExactPauseAndReviewedSet() {
        var active = binding(41, 10, null, 41L, true);
        candidate(active);
        var pause = new Pause(5, 110, 41, "核对范围", 7, now, null, null, null, null, null);
        when(versionUse.current(1, 41)).thenReturn(active);
        when(validations.requirePause(active, 5)).thenReturn(pause);
        var build = builds.get("build-41");
        when(validations.recoveryBuild(source, active)).thenReturn(build);
        when(preflight.requireRelatedTests(1, 10, 441)).thenReturn(List.of(90L, 91L));
        when(pauses.link(eq(5L), isNull(), anyString())).thenReturn(1);
        var result = recovery.startRecovery(1, 41, 5, command);
        String id = result.getTargetId();
        verify(runs).create(id, 341, build.id(), 7, 8, "releases.test", 2, 5L, 41L);
        verify(validations).addQuestions(source, id, List.of(90L, 91L));
        var current = new Pause(5, 110, 41, "核对范围", 7, now, id, 41L, null, null, null);
        when(validations.requirePause(active, 5)).thenReturn(current);
        var run = new Run(id, 341, build.id(), 7, 8, "releases.test", 2, "RUNNING", null, now, 5L, 41L, 241, 1);
        when(validations.readRun(id)).thenReturn(run);
        when(validations.running(run)).thenReturn(true);
        when(validations.remaining(run)).thenReturn(60);
        assertThatThrownBy(() -> recovery.startRecovery(1, 41, 5, command))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("正在运行");
        verify(pauses, never()).restore(anyLong(), anyString(), anyString(), anyLong());
    }

    /**
     * 仅当前成绩可恢复。外部索引核对后仍要复核授权和题目条件。
     */
    @Test
    void requiresExplicitRestorationAndRechecksAfterIndexAccess() {
        var active = binding(41, 10, null, 41L, true);
        candidate(active);
        var id = UUID.randomUUID();
        var current = new Pause(5, 110, 41, "核对范围", 7, now, id.toString(), 41L, null, null, null);
        var passed = new Run(
                id.toString(),
                341,
                "build-41",
                7,
                8,
                "releases.test",
                2,
                "RECOVERY_PASSED",
                null,
                now,
                5L,
                41L,
                241,
                1);
        when(versionUse.current(1, 41)).thenReturn(active);
        when(pauses.active(110)).thenReturn(current);
        when(pauses.history(110)).thenReturn(List.of(current));
        when(validations.requirePause(active, 5)).thenReturn(current);
        when(runs.get(id.toString())).thenReturn(passed);
        when(validations.readRun(id.toString())).thenReturn(passed);
        var build = builds.get("build-41");
        when(validations.verifyRecoveryRun(source, passed)).thenReturn(build);
        var controls = recovery.controls(1, 41);
        assertThat(controls.getActive().getId()).isEqualTo("5");
        assertThat(controls.getRecovery().getState()).isEqualTo("RECOVERY_PASSED");
        var input = new KnowledgeVersionRestoreDTO();
        input.setReason("  已核实修订  ");
        input.setRunId(UUID.randomUUID());
        assertThatThrownBy(() -> recovery.restore(1, 41, 5, command, input)).isInstanceOf(BizIllegalException.class);
        verify(pauses, never()).restore(anyLong(), anyString(), anyString(), anyLong());
        input.setRunId(id);
        when(pauses.restore(5, id.toString(), "已核实修订", 7)).thenReturn(1);
        assertThat(recovery.restore(1, 41, 5, command, input).getVersion()).isEqualTo(2);
        var order = inOrder(validations, indexes, pauses);
        order.verify(validations).verifyRecoveryRun(source, passed);
        order.verify(indexes).verify(build, 441, 9, "proof-41");
        order.verify(validations).verifyRecoveryRun(source, passed);
        order.verify(pauses).restore(5, id.toString(), "已核实修订", 7);
        verify(progress).refresh(1);
    }
}
