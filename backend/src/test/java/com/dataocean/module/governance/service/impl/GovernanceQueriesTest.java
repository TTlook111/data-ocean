package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;
import com.dataocean.module.governance.mapper.GovernanceControlMapper;
import com.dataocean.module.governance.mapper.GovernanceGapMapper;
import com.dataocean.module.governance.mapper.GovernanceRevisionMapper;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.governance.service.impl.GovernanceEntries.Context;
import com.dataocean.module.iam.service.PermissionService;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 核验知识只读取当前确认，页面办理权限和展示证据不参与生产核验。
 */
@ExtendWith(MockitoExtension.class)
class GovernanceQueriesTest {
    /**
     * 真实确认判定。
     */
    @InjectMocks
    private GovernanceQueries queries;

    /**
     * 实际使用限制包含父表禁止。
     */
    @Mock
    private GovernanceControlMapper controls;

    /**
     * 技术变更待核实状态。
     */
    @Mock
    private GovernanceImpacts impacts;

    /**
     * 业务缺口。
     */
    @Mock
    private GovernanceGapMapper gaps;

    /**
     * 只允许读取已确认修订。
     */
    @Mock
    private GovernanceRevisionMapper revisions;

    /**
     * 治理页面动作权限不得影响已确认事实的装配。
     */
    @Mock
    private PermissionService permissions;

    /**
     * 逐次改变实时生产资格，不能跨核验复用上一次放行结果。
     */
    @Test
    void rechecksConfirmedDefinitionWithoutBuildingManagementActions() {
        var item = new GovernanceItemPO();
        item.setId(4L);
        item.setHeadRevisionId(7L);
        item.setLastConfirmedRevisionId(7L);
        var field = GovernanceTarget.column(1, 2, 3);
        var entry = new Context(field, null, null, item, "AVAILABLE", 0);
        var revision = new GovernanceRevisionPO();
        when(revisions.selectById(7L)).thenReturn(revision);
        assertThat(queries.confirmedForKnowledge(entry, false)).isSameAs(revision);

        // 拒绝禁止、待核实、草稿、业务缺口和不可用来源，回退仅豁免使用禁止。
        when(controls.blocked(1, 2, "COLUMN", 3)).thenReturn(true);
        assertThat(queries.confirmedForKnowledge(entry, false)).isNull();
        assertThat(queries.confirmedForKnowledge(entry, true)).isSameAs(revision);
        when(controls.blocked(1, 2, "COLUMN", 3)).thenReturn(false);
        when(impacts.open(4L)).thenReturn(true, false);
        assertThat(queries.confirmedForKnowledge(entry, true)).isNull();
        item.setHeadRevisionId(8L);
        assertThat(queries.confirmedForKnowledge(entry, false)).isNull();
        item.setHeadRevisionId(7L);
        when(gaps.exists(any())).thenReturn(true);
        assertThat(queries.confirmedForKnowledge(entry, false)).isNull();
        assertThat(queries.confirmedForKnowledge(new Context(field, null, null, item, "REMOVED", 0), true))
                .isNull();
        verifyNoInteractions(permissions);
    }
}
