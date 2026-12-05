package com.dataocean.module.query.service;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.Assert;

/**
 * 为平台问数队列提供有界消费，结果补写和解读分别保留调度容量。
 */
@Configuration(proxyBeanMethods = false)
class QueryScheduling {

    /**
     * 单实例的说明生成容量，独立于主问数消费线程。
     */
    private static final int EXPLANATION_CONCURRENCY = 2;

    /**
     * 单实例可以同时处理的问数轮次数。
     */
    private final int concurrency;

    /**
     * 部署按来源连接、平台连接池和模型配额配置单实例容量。
     */
    QueryScheduling(@Value("${dataocean.query.worker-concurrency:8}") int concurrency) {
        Assert.isTrue(concurrency > 0, "dataocean.query.worker-concurrency 必须为正整数");
        this.concurrency = concurrency;
    }

    /**
     * 工作线程可等待模型或源查询，结果补写保留一个可用线程。
     */
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler queryScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.addExact(concurrency, 1));
        scheduler.setThreadNamePrefix("query-worker-");
        return scheduler;
    }

    /**
     * 在专用线程池中处理结果说明，长调用不占用主问数或结果补写名额。
     */
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler queryExplanationScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(EXPLANATION_CONCURRENCY);
        scheduler.setThreadNamePrefix("query-explanation-");
        return scheduler;
    }

    /**
     * 每个主轮最多并行一项输出复核，使用同等容量和有界队列。
     */
    @Bean(defaultCandidate = false)
    ThreadPoolTaskExecutor queryOutputReviewExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(concurrency);
        executor.setMaxPoolSize(concurrency);
        executor.setQueueCapacity(concurrency);
        executor.setThreadNamePrefix("query-output-review-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        return executor;
    }

    /**
     * 为两项审核提供独立执行器，保留其他调度线程的容量。
     */
    @Bean
    QueryReviews queryReviews(@Qualifier("queryOutputReviewExecutor") TaskExecutor executor) {
        return new QueryReviews(executor);
    }

    /**
     * 空队列按固定间隔观察，已有工作时每次调度可再领取一轮。
     */
    @Bean
    ApplicationRunner queryConsumers(@Qualifier("queryScheduler") TaskScheduler scheduler, QueryWorker worker) {
        return args -> {
            // 每个消费者始终只处理一轮，积压时复用刚释放的名额。
            for (int lane = 0; lane < concurrency; lane++) {
                scheduler.scheduleWithFixedDelay(
                        () -> {
                            // 每次最多续领一轮，平台库异常、空队列或线程中断时保留等待。
                            if (worker.work() && !Thread.currentThread().isInterrupted()) {
                                worker.work();
                            }
                        },
                        Duration.ofMillis(600));
            }
        };
    }

    /**
     * 两个消费者各自处理完一份说明后再领取下一份。
     */
    @Bean
    ApplicationRunner explanationConsumers(
            @Qualifier("queryExplanationScheduler") TaskScheduler scheduler, QueryExplanations explanations) {
        return args -> {
            // 各消费者的延迟独立计算，仍由平台库决定具体修订的领取资格。
            for (int lane = 0; lane < EXPLANATION_CONCURRENCY; lane++) {
                scheduler.scheduleWithFixedDelay(explanations::work, Duration.ofMillis(650));
            }
        };
    }
}
