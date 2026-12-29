package com.dataocean.module.access.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.entity.po.AccessRequestPO;
import com.dataocean.module.access.entity.query.AccessListQuery;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 重提和改派后，历史办理人只能回看实际经办的范围。
 */
class AccessRequestHistoryTest extends AccessRequestFixture {

    /**
     * 在第一次要求补充后重提，原经办人失去当前分派且没有处理第二项。
     */
    @BeforeEach
    void changeAssignment() {
        first.setHandledBy(3L);
        first.setState("NEEDS_SUPPLEMENT");
        login(2L);
        when(permissions.has("my-requests.view")).thenReturn(true);
        var original = json.write(service.detail(7L));
        login(3L);
        when(reads.handledItems(7L, 3L)).thenReturn(List.of(11L));
        when(reads.handledSnapshots(7L, 3L)).thenReturn(List.of(original));
        request.setPurpose("重提用途");
        request.setDataNeeded("新资料");
        request.setSupplement("新补充");
        request.setVersion(5);
        first.setHandledBy(null);
        first.setState("PENDING");
        first.setSourceId(103L);
        when(reads.eligible(3L)).thenReturn(false);
    }

    /**
     * 列表和两个详情入口都不能把重提后的正文或改派后的来源拼入旧版本。
     */
    @ParameterizedTest
    @ValueSource(strings = {"handled", "detail", "list"})
    void returnsOnlyHandledRevision(String entry) {
        var query = new AccessListQuery();
        query.setQueue("HANDLED");
        var page = new Page<AccessRequestPO>(1, 10, 1);
        page.setRecords(List.of(request));
        when(reads.requests(any(), eq(3L), eq("HANDLED"), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(page);

        var result =
                switch (entry) {
                    case "list" -> service.list(query, false).getItems().get(0);
                    case "handled" -> service.handledDetail(7L);
                    default -> service.detail(7L);
                };

        assertThat(result.getPurpose()).isEqualTo("原申请");
        assertThat(result.getDataNeeded()).isEqualTo("基础资料");
        assertThat(result.getSupplement()).isEqualTo("原补充");
        assertThat(result.getItems()).singleElement().satisfies(item -> {
            // 只显示实际经办的来源，不能泄露新分派。
            assertThat(item.getState()).isEqualTo("NEEDS_SUPPLEMENT");
            assertThat(item.getSource().getId()).isEqualTo("101");
            assertThat(item.getApplication().getSupplement()).isEqualTo("原补充");
        });
        assertThat(result.isPlanAvailable()).isFalse();
    }

    /**
     * 丢失对应快照时不可用当前内容替代，当前申请人仍能回看新版本。
     */
    @Test
    void doesNotFallBackToCurrentWhenSnapshotIsMissing() {
        when(reads.handledSnapshots(7L, 3L)).thenReturn(List.of());
        assertThatThrownBy(() -> service.handledDetail(7L)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.detail(7L)).isInstanceOf(BizIllegalException.class);

        login(2L);
        assertThat(service.detail(7L).getPurpose()).isEqualTo("重提用途");
    }
}
