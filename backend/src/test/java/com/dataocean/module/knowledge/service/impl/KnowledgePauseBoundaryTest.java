package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.knowledge.entity.dto.KnowledgeVersionPauseDTO;
import com.dataocean.module.knowledge.mapper.KnowledgeQueryCheckMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeVersionPauseMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 暂停范围以当前生效绑定和来源授权为准，不能影响切版后的其他目标。
 */
class KnowledgePauseBoundaryTest extends KnowledgeReleaseFixture {
    /**
     * 当前使用限制。
     */
    private final KnowledgeVersionPauseMapper paused = mock(KnowledgeVersionPauseMapper.class);

    /**
     * 通过真实发布引用进行暂停和回读。
     */
    private final KnowledgeVersionUse service = new KnowledgeVersionUse(
            catalog,
            bindings,
            batches,
            paused,
            withdrawals,
            links,
            documents,
            references,
            models,
            commands,
            audit,
            permissions,
            access,
            mock(KnowledgeQueryCheckMapper.class));
    /**
     * 当前绑定可暂停一次，停用后新问数立即受限，历史记录仍然保留。
     */
    @Test
    void pausesExactlyTheCurrentScope() {
        var current = binding(41L, 10L, null, 41L, true);
        var input = new KnowledgeVersionPauseDTO("  核对来源变化  ");
        var receipt = service.pause(1, 41L, command, input);
        verify(paused).create(Long.parseLong(receipt.getTargetId()), current.scopeId(), 41L, "核对来源变化", 7L);
        verify(audit)
                .record(argThat(record -> record.getTargetId().equals(receipt.getTargetId())
                        && "versions.pause".equals(record.getActionCode())));
        when(paused.isPaused(current.scopeId())).thenReturn(true);
        assertThatThrownBy(() -> service.pause(1, 41L, command, input)).hasMessageContaining("已暂停");
        assertThat(service.current(1, 41L)).isEqualTo(current);
        assertThatThrownBy(() -> service.requireForQuery(1L, 41L)).hasMessageContaining("暂停");
    }

    /**
     * 原绑定已切换、撤下或未完成核实，不能向当前范围写入限制。
     */
    @ParameterizedTest
    @ValueSource(strings = {"切版", "撤下", "未核实", "无绑定"})
    void refusesOutdatedPauseAction(String change) {
        var current = binding(41L, 10L, null, "切版".equals(change) ? 42L : 41L, !"未核实".equals(change));
        if ("撤下".equals(change)) when(withdrawals.withdrawn(current.id())).thenReturn(true);
        if ("无绑定".equals(change)) when(bindings.get(1L, 41L)).thenReturn(null);
        assertThatThrownBy(() -> service.pause(1, 41L, command, new KnowledgeVersionPauseDTO("重新检查")))
                .isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(audit);
        verify(paused, never()).create(anyLong(), anyLong(), anyLong(), anyString(), anyLong());
    }
}
