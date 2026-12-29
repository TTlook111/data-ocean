package com.dataocean.module.model.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.overview.OverviewQuery;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.model.entity.dto.ModelCallFinishDTO;
import com.dataocean.module.model.entity.dto.ModelCallStartDTO;
import com.dataocean.module.model.mapper.ModelCallOverviewMapper;
import com.dataocean.module.model.mapper.ModelCallOverviewMapper.ModelUsage;
import com.dataocean.module.model.mapper.ModelCallOverviewMapper.Usage;
import com.dataocean.module.model.mapper.ModelCallReceiptMapper;
import com.dataocean.module.model.mapper.ModelCallReceiptMapper.Identity;
import com.dataocean.module.model.mapper.ModelMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 模型调用登记重放、迟到写回与未知用量的诊断保护。
 */
class ModelCallRecoveryTest {
    /**
     * 供应方调用登记及结果。
     */
    private final ModelCallReceiptMapper records = mock(ModelCallReceiptMapper.class);

    /**
     * 回执重放入口。
     */
    private final ModelCallReceiptServiceImpl receipts = new ModelCallReceiptServiceImpl(records);

    /**
     * 同一次外发的唯一标识。
     */
    private final UUID id = UUID.randomUUID();

    /**
     * 固定节点及模型修订。
     */
    private final ModelCallStartDTO start = new ModelCallStartDTO();
    /**
     * 重试只能携带与原任务一致的调用身份。
     */
    @BeforeEach
    void prepare() {
        start.setModule("QUERY");
        start.setOriginId("request");
        start.setNodeCode("intent");
        start.setRevisionId("8");
    }

    /**
     * 接收响应丢失后同身份可以重传，不能跨任务、节点或修订占用原编号。
     */
    @ParameterizedTest
    @ValueSource(strings = {"module", "origin", "node", "revision", "missing"})
    void bindsRetryToOriginalIdentity(String fault) {
        var identity = new Identity("QUERY", "request", "intent", 8L);
        when(records.identity(id.toString())).thenReturn(identity);
        receipts.start(id, start);
        switch (fault) {
            case "module" -> start.setModule("KNOWLEDGE");
            case "origin" -> start.setOriginId("other");
            case "node" -> start.setNodeCode("other");
            case "revision" -> start.setRevisionId("9");
            case "missing" -> when(records.identity(id.toString())).thenReturn(null);
            default -> throw new AssertionError(fault);
        }
        assertThatThrownBy(() -> receipts.start(id, start))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("身份无效");
    }

    /**
     * 结果重传可以确认已有记录，未知编号不能凭写回创建一笔成功调用。
     */
    @Test
    void distinguishesLateResultFromMissingRegistration() {
        var result = new ModelCallFinishDTO();
        result.setFailureCode("MODEL_RESULT_UNKNOWN");
        when(records.finish(id.toString(), result)).thenReturn(1, 0, 0);
        when(records.identity(id.toString())).thenReturn(new Identity("QUERY", "request", "intent", 8L), null);
        receipts.finish(id, result);
        receipts.finish(id, result);
        assertThatThrownBy(() -> receipts.finish(id, result)).isInstanceOf(BizIllegalException.class);
        verify(records, never()).start(anyString(), anyString(), anyString(), anyString(), anyLong());
    }

    /**
     * 没有调用、待核查的调用和只有部分用量的调用不能合并为同一个零值。
     */
    @Test
    void keepsUnknownUsageSeparateFromZero() {
        var mapper = mock(ModelCallOverviewMapper.class);
        var service = new ModelCallOverviewServiceImpl(
                mock(AuthorizationGuard.class), mock(PermissionService.class), mapper, mock(ModelMapper.class));
        var query = new OverviewQuery();
        var now = LocalDateTime.of(2026, 1, 5, 3, 0);
        query.setFromDate(now.toLocalDate().minusDays(2));
        query.setToDate(now.toLocalDate());
        when(mapper.now()).thenReturn(now);
        when(mapper.usage(any()))
                .thenReturn(List.of(
                        new Usage(0, null, null, 0, 0, 0, 0, 0),
                        new Usage(1, null, null, 0, 0, 1, 1, 0),
                        new Usage(2, 21L, null, 1, 0, 0, 1, 0),
                        new Usage(3, 21L, null, 1, 0, 1, 2, 0)));
        when(mapper.ranking(any())).thenReturn(List.of(new ModelUsage("8", "示例", 21L)));

        var result = service.overview(query);

        assertThat(result.getPoints()).extracting(row -> row.tokens()).containsExactly(0L, null, 21L);
        assertThat(result.getTotal().uncertain()).isEqualTo(1);
        assertThat(result.getTotal().output()).isNull();
        assertThat(result.getTotal().completeUsage()).isZero();
        assertThat(result.getRanking()).singleElement().satisfies(row -> assertThat(row.tokens())
                .isEqualTo(21L));
    }
}
