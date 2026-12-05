package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.scheduling.TaskScheduler;

/**
 * 验证实际线程调度能同时处理有限数量的轮次，并保留后台任务容量。
 */
class QuerySchedulingTest {

    /**
     * 阻塞主问数及说明消费者，确认两组可并行，结果补写还有线程可用。
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4, 8, 12})
    void consumesOnlyConfiguredRowsAndReservesMaintenanceThreads(int concurrency) throws Exception {
        var scheduling = new QueryScheduling(concurrency);
        var scheduler = scheduling.queryScheduler();
        var explanationScheduler = scheduling.queryExplanationScheduler();
        var worker = mock(QueryWorker.class);
        var explanations = mock(QueryExplanations.class);
        var processing = new CountDownLatch(concurrency);
        var explaining = new CountDownLatch(2);
        var maintenance = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
                    // 模拟已经领取轮次，等待真实模型或 JDBC 返回。
                    processing.countDown();
                    awaitRelease(release);
                    return false;
                })
                .when(worker)
                .work();
        doAnswer(invocation -> {
                    // 说明通过自己的线程池工作，主问数被阻塞时也能同时开始两份。
                    assertThat(Thread.currentThread().getName()).startsWith("query-explanation-");
                    explaining.countDown();
                    awaitRelease(release);
                    return null;
                })
                .when(explanations)
                .work();
        Runnable background = () -> {
            // 说明和主问数都在处理时，结果补写仍能取得预留线程。
            maintenance.countDown();
            awaitRelease(release);
        };
        scheduler.initialize();
        explanationScheduler.initialize();
        try {
            // 走正式应用启动调用，验证固定延迟任务可以真正重叠。
            scheduling.queryConsumers(scheduler, worker).run(new DefaultApplicationArguments());
            assertThat(processing.await(5, TimeUnit.SECONDS)).isTrue();
            scheduling.explanationConsumers(explanationScheduler, explanations).run(new DefaultApplicationArguments());
            assertThat(explaining.await(5, TimeUnit.SECONDS)).isTrue();
            scheduler.execute(background);
            assertThat(maintenance.await(5, TimeUnit.SECONDS)).isTrue();
            verify(worker, times(concurrency)).work();
            verify(explanations, times(2)).work();
        } finally {
            // 先释放模拟调用，再销毁调度器，避免单测遗留线程。
            release.countDown();
            explanationScheduler.destroy();
            scheduler.destroy();
        }
    }

    /**
     * 完成后可立即探查积压，空队列只查一次，单次调度续领有上限。
     */
    @Test
    void immediatelyChecksForOneMoreRowOnlyWhenWorkWasHandled() throws Exception {
        var scheduler = mock(TaskScheduler.class);
        var worker = mock(QueryWorker.class);
        when(worker.work()).thenReturn(true, true, false);
        new QueryScheduling(1).queryConsumers(scheduler, worker).run(new DefaultApplicationArguments());
        var task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(task.capture(), eq(Duration.ofMillis(600)));

        // 忙时最多两轮，下一次空闲只做一次探查。
        task.getValue().run();
        verify(worker, times(2)).work();
        task.getValue().run();
        verify(worker, times(3)).work();
    }

    /**
     * 保留并发任务直到主测试核对容量，并容纳调度器销毁时的中断。
     */
    private void awaitRelease(CountDownLatch release) {
        try {
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            // 调度器正在停止，结束测试任务。
            Thread.currentThread().interrupt();
        }
    }
}
