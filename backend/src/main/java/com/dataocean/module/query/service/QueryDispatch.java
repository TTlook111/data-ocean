package com.dataocean.module.query.service;

import com.dataocean.module.query.service.QueryModels.Run;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 新协议仅传递已经核验的观察事实，Python 决定下一步，Java 验证该阶段允许的工具。
 *
 * @param models 受认证的内部服务
 * @param run 当前持有执行资格的轮次
 */
record QueryDispatch(QueryModels models, Run run) {

    /**
     * Python 上下文和调度的封闭动作，不含执行或交付授权。
     */
    enum Action {
        SUMMARY,
        UNDERSTAND,
        RECALL,
        WAIT,
        RERANK,
        USE_HITS,
        PLAN,
        REUSE,
        EXPAND,
        REPAIR,
        STOP,
        UNSUPPORTED_TIME_WINDOWS,
        REVIEW,
        DUAL_REVIEW,
        RETRY_REVIEW
    }

    /**
     * 每个阶段使用一个独立的可恢复步骤。
     */
    enum Stage {
        OPEN,
        HISTORY,
        INTENT,
        HITS,
        EVIDENCE,
        INVALID,
        COMPILED,
        REVIEW_ERROR
    }

    /**
     * 受控的调度输入，不传业务数据或模型凭据。
     *
     * @param version 冻结的协议号
     * @param stage 已完成的授权阶段
     * @param facts 本次确认成立的观察
     */
    record Observation(int version, Stage stage, List<String> facts) {}

    /**
     * 服务端只能选择当前阶段可执行的下一项。
     *
     * @param stage 原请求阶段
     * @param action 请求的动作
     */
    record Decision(Stage stage, Action action) {}

    /**
     * 确认是否为启用跨阶段调度的冻结请求。
     */
    boolean active() {
        return QueryProtocol.dispatched(run.workflowVersion());
    }

    /**
     * Java 提供进入该工具的必要条件，禁止回包跨阶段跳过核权。
     */
    Action next(Stage stage, Set<Action> allowed, String... observations) {
        var facts = new ArrayList<String>();
        for (var fact : observations) {
            if (fact != null) {
                facts.add(fact);
            }
        }
        var decision = models.dispatch(run, new Observation(3, stage, List.copyOf(facts)));
        if (decision == null
                || decision.stage() != stage
                || decision.action() == null
                || !allowed.contains(decision.action())) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return decision.action();
    }

    /**
     * 即使调度回包省略输出审核，也不能降低平台的披露限制。
     */
    boolean dualReview(Long outputRevision) {
        if (!active()) {
            return outputRevision != null;
        }
        var result = next(
                Stage.COMPILED,
                Set.of(Action.REVIEW, Action.DUAL_REVIEW),
                outputRevision == null ? null : "OUTPUT_REQUIRED");
        if ((result == Action.DUAL_REVIEW) != (outputRevision != null)) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return result == Action.DUAL_REVIEW;
    }
}
