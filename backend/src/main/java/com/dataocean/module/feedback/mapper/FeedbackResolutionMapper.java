package com.dataocean.module.feedback.mapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;


/**
 * 处理结果与复验保存各自的不可变版本。
 */
public interface FeedbackResolutionMapper {

    /**
     * 已提交的处理结果，按处理路径保留适用的发布或实际修正责任。
     */
    record ResultRecord(
            long issueId,
            int version,
            long authorId,
            String impact,
            String summary,
            String checkMethod,
            String referenceText,
            String regression,
            LocalDateTime submittedAt,
            Long knowledgeBindingId,
            /**
             * 源系统实际修正人或团队，其他处理路径为空。
             */
            String sourceRepairer) {}

    /**
     * 人工复验绑定当次处理结果、本人身份及有效授权摘要。
     */
    record Verification(
            long issueId,
            int version,
            int resultVersion,
            long verifierId,
            String contextSignature,
            String decision,
            String testScope,
            String expected,
            String actual,
            String dataBasis,
            LocalDateTime verifiedAt,
            String recheckRequestId) {}

    /**
     * 只读取事项当前指向的结果，不用最新时间猜测有效版本。
     */
    ResultRecord result(long issue, int version);

    /**
     * 查看确切人工复验修订。
     */
    Verification verification(long issue, int version);

    /**
     * @param actual 这次失败所记录的实际结果
     * @param dataBasis 复验所用条件或证据
     * @param checkMethod 提交生效版本时记录的覆盖依据
     */
    record FailedKnowledgeAttempt(String actual, String dataBasis, String checkMethod) {}

    /**
     * 从最新到最早读取同一生效绑定的失败记录，也识别整批发布中的成员版本。
     */
    List<FailedKnowledgeAttempt> failedKnowledgeAttempts(long issue, long binding);

    /**
     * 写入前复核同一版本的全部旧依据，回看界面使用同一批来源事实。
     */
    default List<String> failedKnowledgeEvidence(long issue, long binding) {
        return failedKnowledgeAttempts(issue, binding).stream()
                .flatMap(attempt -> Stream.of(attempt.checkMethod(), attempt.dataBasis()))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    /**
     * 原处理结果在重试或转派后仍能按版本回查。
     */
    void appendResult(ResultRecord record);

    /**
     * 每次人工复验追加记录并与事实结果同时提交。
     */
    void appendVerification(Verification record);

    /**
     * 提交修复推进待验证，旧复验不能用于新处理结果。
     */
    int submit(long issue, int current, int next);

    /**
     * 通过后仍需结案，不通过回到处理中等待补正。
     */
    int verify(long issue, int current, int next, String status);

    /**
     * 结案仅在当前事项锁和有效复验条件内完成。
     */
    int close(long issue, int current, String status);
}
