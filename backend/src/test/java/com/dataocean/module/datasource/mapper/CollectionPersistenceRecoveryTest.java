package com.dataocean.module.datasource.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.entity.po.CollectionTaskPO;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 验证采集接管、领取和终态写入冲突不得污染当前代次。
 */
class CollectionPersistenceRecoveryTest {
    /**
     * 持久化执行代次。
     */
    private final CollectionTaskMapper records = mock(CollectionTaskMapper.class);

    /**
     * 源连接核实记录。
     */
    private final CollectionExecutionMapper executions = mock(CollectionExecutionMapper.class);

    /**
     * 来源占位。
     */
    private final DatasourceRecordMapper sources = mock(DatasourceRecordMapper.class);

    /**
     * 候选状态。
     */
    private final CollectionSnapshotMapper snapshots = mock(CollectionSnapshotMapper.class);

    /**
     * 任务和候选共同写入的边界。
     */
    private final CollectionMapper tasks = new CollectionMapper(records, executions, sources, snapshots);

    /**
     * 原代次。
     */
    private final CollectionTaskPO task = new CollectionTaskPO();
    /**
     * 按原代次接管，不能在竞争失败后给新代次打上中断标记。
     */
    @BeforeEach
    void prepare() {
        task.setId("task");
        task.setSourceId(3L);
        task.setRunVersion(4);
    }

    /**
     * 原版本未更新时阻止继续接管和观察另一进程持有的会话。
     */
    @Test
    void rejectsFailedGenerationChange() {
        when(records.takeOver("task", 4)).thenReturn(0);
        assertThatThrownBy(() -> tasks.takeOver(task)).isInstanceOf(IllegalStateException.class);
        verify(records, never()).uncertain(any(), any(), any());
        verifyNoInteractions(executions);
    }

    /**
     * 正常接管时保留最初的失败证据，只有待核实状态写入成功才更新连接状态。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preservesRecordedCause(boolean failed) {
        if (failed) {
            task.setFailureCode("SOURCE_NETWORK");
            task.setFailureMessage("连接失败");
        }
        when(records.takeOver("task", 4)).thenReturn(1);
        when(records.uncertain(eq("task"), anyString(), anyString())).thenReturn(1);
        tasks.takeOver(task);
        verify(records)
                .uncertain(
                        "task", failed ? "SOURCE_NETWORK" : "WORKER_INTERRUPTED", failed ? "连接失败" : "采集执行进程中断，正在核实原连接");
        verify(executions).uncertain("task");
    }

    /**
     * 没有候选时领取必须回滚，已经被他人领取时不得启动候选。
     */
    @Test
    void cannotClaimWithoutSnapshot() {
        when(records.claim("task", "owner", 60)).thenReturn(0, 1);
        assertThat(tasks.claim(task, "owner", 60)).isFalse();
        verifyNoInteractions(snapshots);
        assertThatThrownBy(() -> tasks.claim(task, "owner", 60)).hasMessageContaining("缺少候选");
    }

    /**
     * 只有终态已更新才可以放弃候选并释放占位。
     */
    @Test
    void releasesSourceOnlyAfterTerminalUpdate() {
        when(records.finishWithoutCatalog("task", "CANCELLED", null, null)).thenReturn(0, 1);
        assertThat(tasks.finishWithoutCatalog(task, "CANCELLED", null, null)).isFalse();
        verifyNoInteractions(sources, snapshots);
        assertThat(tasks.finishWithoutCatalog(task, "CANCELLED", null, null)).isTrue();
        var order = inOrder(snapshots, sources);
        order.verify(snapshots).abandon("task", "CANCELLED");
        order.verify(sources).releaseTask(3L, "task");
    }
}
