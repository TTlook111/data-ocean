package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

/**
 * 独立复核必须实际重叠，等待和结果优先级不能放宽源端派发条件。
 */
class QueryReviewsTest {

    /**
     * 两项复核要能互相等到对方开始，而且结果返回时输出已经收尾。
     */
    @Test
    void overlapsBothRequiredReviewsAndWaitsForOutput() {
        var executor = Executors.newSingleThreadExecutor();
        var semanticStarted = new CountDownLatch(1);
        var outputStarted = new CountDownLatch(1);
        var outputComplete = new AtomicBoolean();
        try {
            // 使用真正独立的线程验证并行握手，串行实现会超时。
            new QueryReviews(executor)
                    .requireAllowed(
                            () -> {
                                semanticStarted.countDown();
                                await(outputStarted);
                            },
                            () -> {
                                outputStarted.countDown();
                                await(semanticStarted);
                                outputComplete.set(true);
                            });
            assertThat(outputComplete).isTrue();
        } finally {
            // 测试线程池随用例释放。
            executor.shutdownNow();
        }
    }

    /**
     * 语义失败优先，语义通过时恢复输出拒绝或回执待核实的原异常。
     */
    @Test
    void preservesFailurePriorityAndPendingReceipt() {
        var reviews = new QueryReviews(Runnable::run);
        var insufficient = QueryFailure.knowledge();
        var denied = QueryFailure.denied();
        var pending = new QueryFailure("RECOVERY_PENDING");

        assertThatThrownBy(() -> reviews.requireAllowed(
                        () -> {
                            // 语义不足不能被已收到的输出拒绝替换。
                            throw insufficient;
                        },
                        () -> {
                            throw denied;
                        }))
                .isSameAs(insufficient);
        assertThatThrownBy(() -> reviews.requireAllowed(
                        () -> {
                            // 语义通过后，输出仍必须获得独立的确定结论。
                        },
                        () -> {
                            throw pending;
                        }))
                .isSameAs(pending);
    }

    /**
     * 有界线程池拒绝时走原顺序，无输出限制时不申请额外线程。
     */
    @Test
    void usesTheSequentialOrderWhenParallelCapacityIsUnavailable() {
        var reviews = new QueryReviews(task -> {
            // 模拟没有并行容量，保持本轮原有的检查顺序。
            throw new RejectedExecutionException();
        });
        var order = new ArrayList<String>();
        reviews.requireAllowed(() -> order.add("semantic"), () -> order.add("output"));
        assertThat(order).containsExactly("semantic", "output");

        order.clear();
        reviews.requireAllowed(() -> order.add("semantic"), null);
        assertThat(order).containsExactly("semantic");
    }

    /**
     * 有界等待避免并行用例失败时挂住构建。
     */
    private void await(CountDownLatch latch) {
        try {
            // 对方必须在当前检查未结束时进入另一个节点。
            assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException stopped) {
            // 保留测试线程的中断并报告握手没有完成。
            Thread.currentThread().interrupt();
            throw new AssertionError(stopped);
        }
    }
}
