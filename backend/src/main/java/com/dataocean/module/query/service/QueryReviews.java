package com.dataocean.module.query.service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 复核同一份已核准外发的计划，语义与输出限制都通过后才允许派发。
 *
 * @param executor 独立于问数领取与结果回写的输出复核线程池
 */
record QueryReviews(Executor executor) {

    /**
     * 没有输出限制时仅做语义复核。有两项时等两项结算，保留语义失败的原终态。
     */
    void requireAllowed(Runnable semantic, Runnable output) {
        if (output == null) {
            // 无输出限制时不占用后台复核容量。
            semantic.run();
            return;
        }
        CompletableFuture<Void> pending;
        try {
            // 复核同一份已经完成本地核验的计划，各自使用原节点的派发与回执。
            pending = CompletableFuture.runAsync(output, executor);
        } catch (RejectedExecutionException unavailable) {
            // 没有拿到并行容量时沿用原来的顺序和失败优先级。
            semantic.run();
            output.run();
            return;
        }
        try {
            // 语义失败时仍给已经受理的输出节点收尾，避免遗留同轮后台任务。
            semantic.run();
        } finally {
            // 等待实际结果或错误，输出错误不能覆盖语义的原因。
            pending.handle((ignored, failure) -> null).join();
        }
        try {
            // 语义通过后恢复输出节点的真实失败类别和续作语义。
            pending.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) {
                // 节点业务异常经原问数边界处理，不改写待核实回执。
                throw cause;
            }
            if (failure.getCause() instanceof Error cause) {
                // 保留执行器封装前的严重故障语义。
                throw cause;
            }
            throw failure;
        }
    }
}
