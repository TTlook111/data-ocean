package com.dataocean.module.query.service;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.Assert;

/**
 * 为平台问数队列提供有界消费，结果补写和解读分别保留调度容量。
 */
@Configuration(proxyBeanMethods = false)
class QueryScheduling {

    /**
     * 单实例可以同时处理的问数轮次数。
     */
    private final int concurrency;

    /**
     * 部署可按来源连接和模型配额调整并发，单实例容量限制为四轮。
     */
    QueryScheduling(@Value("${dataocean.query.worker-concurrency:2}") int concurrency) {
        Assert.isTrue(concurrency >= 1 && concurrency <= 4, "dataocean.query.worker-concurrency 必须在 1 到 4 之间");
        this.concurrency = concurrency;
    }

    /**
     * 工作线程可等待模型或源查询，结果补写与解读各有一个可用线程。
     */
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler queryScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(concurrency + 2);
        scheduler.setThreadNamePrefix("query-worker-");
        return scheduler;
    }

    /**
     * 每个固定延迟任务一次领取一轮，待处理轮次留在平台库。
     */
    @Bean
    ApplicationRunner queryConsumers(@Qualifier("queryScheduler") TaskScheduler scheduler, QueryWorker worker) {
        return args -> {
            // 每个消费者在上一轮处理完成后才再次领取。
            for (int lane = 0; lane < concurrency; lane++) {
                scheduler.scheduleWithFixedDelay(worker::work, Duration.ofMillis(600));
            }
        };
    }
}
