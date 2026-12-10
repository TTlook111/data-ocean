package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.module.datasource.entity.po.CollectionTaskPO;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 按采集任务表的主键及条件访问任务事实。
 */
public interface CollectionTaskMapper extends BaseMapper<CollectionTaskPO> {

    /**
     * 接收任务时固定来源、发起依据和排队期限，接收时刻由同一条语句生成。
     */
    int accept(
            @Param("row") CollectionTaskPO row,
            @Param("credential") Long credential,
            @Param("actorKind") String actorKind,
            @Param("scheduleRevision") Integer scheduleRevision,
            @Param("cycle") Long cycle,
            @Param("due") LocalDateTime due,
            @Param("timeZone") String timeZone);

    /**
     * 在任务状态转换前取得排他锁，与原有领取和恢复流程共用。
     */
    CollectionTaskPO lock(String id);

    /**
     * 按平台时钟选择租约已过期或到期重核的执行。
     */
    List<String> recoverable();

    /**
     * 仅领取仍处于排队状态的任务，并同时计算租约及执行期限。
     */
    int claim(@Param("task") String task, @Param("owner") String owner, @Param("timeout") int timeout);

    /**
     * 仅为当前未取消且仍在预算内的执行代次续租。
     */
    int pulse(
            @Param("task") String task,
            @Param("owner") String owner,
            @Param("runVersion") int runVersion,
            @Param("phase") String phase);

    /**
     * 记录等待核实停止的状态，同时延后重核与租约时点。
     */
    int uncertain(@Param("task") String task, @Param("code") String code, @Param("message") String message);

    /**
     * 仅废止调用者已核对的旧工作代次。
     */
    default int takeOver(String task, int runVersion) {
        return update(Wrappers.<CollectionTaskPO>lambdaUpdate()
                .eq(CollectionTaskPO::getId, task)
                .eq(CollectionTaskPO::getRunVersion, runVersion)
                .eq(CollectionTaskPO::getState, "RUNNING")
                .setIncrBy(CollectionTaskPO::getRunVersion, 1)
                .set(CollectionTaskPO::getLeaseOwner, null)
                .setSql("stream_epoch=UUID()"));
    }

    /**
     * 首次接收取消时同时记录取消、停止请求及其状态版本。
     */
    default int requestCancel(String task, String reason) {
        return update(Wrappers.<CollectionTaskPO>lambdaUpdate()
                .eq(CollectionTaskPO::getId, task)
                .in(CollectionTaskPO::getState, "QUEUED", "RUNNING")
                .isNull(CollectionTaskPO::getCancelRequestedAt)
                .set(CollectionTaskPO::getCancelReason, reason)
                .set(CollectionTaskPO::getExecutionState, "STOP_REQUESTED")
                .setIncrBy(CollectionTaskPO::getVersion, 1)
                .setSql("cancel_requested_at=UTC_TIMESTAMP(3),stop_requested_at=UTC_TIMESTAMP(3)"));
    }

    /**
     * 确认指定未结束任务的终态，清理租约并记录停止与结束时刻。
     */
    int finishWithoutCatalog(
            @Param("task") String task,
            @Param("terminal") String terminal,
            @Param("code") String code,
            @Param("message") String message);

    /**
     * 只将运行中的任务记为成功，释放原工作者租约。
     */
    default int finishSuccess(String task) {
        return update(Wrappers.<CollectionTaskPO>lambdaUpdate()
                .eq(CollectionTaskPO::getId, task)
                .eq(CollectionTaskPO::getState, "RUNNING")
                .set(CollectionTaskPO::getState, "SUCCEEDED")
                .set(CollectionTaskPO::getExecutionState, "STOPPED")
                .set(CollectionTaskPO::getPhase, null)
                .set(CollectionTaskPO::getLeaseUntil, null)
                .set(CollectionTaskPO::getLeaseOwner, null)
                .setIncrBy(CollectionTaskPO::getVersion, 1)
                .setSql("ended_at=UTC_TIMESTAMP(3),stop_confirmed_at=UTC_TIMESTAMP(3)"));
    }
}
