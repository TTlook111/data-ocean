package com.dataocean.module.knowledge.service.impl;

import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.knowledge.service.KnowledgeValidationWire.Status;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 可靠派发并回读同一逐题召回运行。
 */
@Component
@Slf4j
@ConditionalOnProperty(name = "dataocean.governance-ai.enabled", havingValue = "true")
@RequiredArgsConstructor
public class KnowledgeValidationDispatch {

    /**
     * 复用现有有界机器身份 HTTP 客户端。
     */
    @Qualifier("governancePythonClient")
    private final RestClient worker;

    /**
     * 确切运行及业务回执。
     */
    private final KnowledgeValidations validations;

    /**
     * 自然语言阶段仅观察已登记问数，恢复后不得从固定计划直接构造交付。
     */
    @Scheduled(fixedDelay = 1500)
    public void observeQueries() {
        validations.observeQueries();
    }

    /**
     * 网络结果未知时只重投原运行编号。
     */
    @Scheduled(fixedDelay = 1000)
    public void tick() {
        var run = validations.claimDispatch();
        if (run == null) {
            return;
        }
        Status status = null;
        try {
            var bytes = worker.put()
                    .uri("/internal/v1/tasks/knowledge/validations/{id}/1", run.id())
                    .retrieve()
                    .body(byte[].class);
            // 两种队列的代次和终态都必须按原始类型核对，未知回包继续观察原任务。
            status = bytes == null ? null : JsonCodec.readStrict(bytes, Status.class);
        } catch (RestClientException | JacksonException unknown) {
            // 日志只保留任务关联号。
            log.debug("验证召回待核实，runId={}", run.id());
        }
        validations.apply(run, status);
    }
}
