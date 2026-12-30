package com.dataocean.module.query.mapper;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 单条请求状态的防重、抢占、执行和交付条件。
 */
public interface QueryRequestMapper {

    /**
     * 普通会话只能采用 UUID。内部验收不创建用户会话，按专用值隔离读取。
     */
    String VALIDATION_CONVERSATION = "KNOWLEDGE_VALIDATION";

    /**
     * 权威请求记录，正文和安全检查只在对应任务内部消费。
     *
     * @param sourceSession 派发前已核对的源实例和原会话身份，旧轮次可能没有登记
     * @param failureGapKey 已核实知识缺口的受控指纹，供可靠入队复用开放事项
     */
    record Request(
            String id,
            long userId,
            long authenticationVersion,
            long sourceId,
            String commandId,
            String previousId,
            String question,
            String clarification,
            String supplement,
            String clarificationCommand,
            boolean cancelRequested,
            String state,
            String executionState,
            String executionId,
            Long bindingId,
            String ruleSignature,
            String reasoning,
            String result,
            int remainingMillis,
            LocalDateTime processingStartedAt,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            LocalDateTime executedAt,
            String conversationId,
            boolean inheritContext,
            int runVersion,
            LocalDateTime leaseUntil,
            String runInput,
            byte[] commandFingerprint,
            byte[] executionFingerprint,
            String usageRefs,
            String failurePhase,
            String failureCode,
            String failureRuleSignature,
            String failureGapKey,
            String failureEventId,
            String recheckOriginId,
            String sourceSession) {

        /**
         * 仅用于区分服务器创建的验收请求，使用候选时另查不可伪造的逐题关联。
         */
        public boolean validation() {
            return VALIDATION_CONVERSATION.equals(conversationId);
        }
    }

    /**
     * 写回执行许可时固定的已校验输入。
     *
     * @param sourceSession 源实例与会话的核实标识，与执行编号同一条语句登记
     */
    record Permit(
            String id,
            int run,
            String execution,
            long binding,
            String signature,
            String reasoning,
            byte[] fingerprint,
            String usageRefs,
            String sourceSession) {}

    /**
     * 轮次与其初次请求的关系。
     */
    record Input(
            String id,
            long user,
            long authentication,
            long source,
            String command,
            String previous,
            String question,
            String conversation,
            boolean inherit,
            byte[] fingerprint,
            String recheckOriginId,
            String supplement) {}

    /**
     * 使用同一业务主键回读，调用方核验来源和本人。
     */
    Request get(String id);

    /**
     * 批量核权与进度订阅所需的最小投影。结果仅取是否存在，正文留在单轮详情。
     */
    record ReadHead(
            String id,
            long sourceId,
            String state,
            String executionState,
            boolean cancelRequested,
            int runVersion,
            LocalDateTime updatedAt,
            LocalDateTime executedAt,
            String executionId,
            boolean hasResult,
            Long bindingId,
            String ruleSignature,
            int remainingMillis,
            Integer explanationRevision,
            String explanationStatus,
            LocalDateTime explanationUpdatedAt,
            Long explanationModelRevisionId,
            String explanationFailureCode,
            String explanationText) {}

    /**
     * 一次定位本人可见窗口的状态及最新说明修订。来源与会话用于工作台，单轮订阅按本人及原编号限制。
     */
    List<ReadHead> readHeads(
            @Param("user") long user,
            @Param("source") Long source,
            @Param("conversation") String conversation,
            @Param("ids") List<String> ids);

    /**
     * 仅在受限输出尚无当前已核验版本时，批量取回实际结果做单元格检查。
     */
    List<SavedResult> readResultContents(
            @Param("user") long user,
            @Param("source") long source,
            @Param("signature") String signature,
            @Param("ids") List<String> ids);

    /**
     * 平台库内的原始快照只用于服务端内容校验，不进入工作台核对响应。
     */
    record SavedResult(String id, String result) {}

    /**
     * 解释幂等命令在原请求锁内串行提交。
     */
    Request lock(String id);

    /**
     * 说明工作者先取得原请求行锁，遇到其他操作正在处理的请求便尝试下一项。
     */
    Request tryLockForExplanation(String id);

    /**
     * 仅锁和当前提问人匹配的回答。
     */
    Request lockOwned(String id, long user);

    /**
     * 同用户的同一原命令可恢复提交。
     */
    Request byCommand(long user, String command);

    /**
     * 源端执行尚未核实时，同样的问题不能借新编号重复派发。
     */
    boolean hasUnresolved(long user, long source, String question);

    /**
     * 相同执行指纹的派发阻塞依据。仅处在源端查询时限内的运行可短暂等待。
     *
     * @param id 占用指纹的原执行轮次
     * @param canWait 原执行仍在正常运行窗口内
     */
    record EquivalentExecution(String id, boolean canWait) {}

    /**
     * 按已核验的实际 SQL 和参数寻找未结算执行，优先返回任何待核实的阻塞。
     */
    EquivalentExecution unresolvedEquivalentExecution(
            long user, long source, byte[] fingerprint, String id, int timeoutSeconds);

    /**
     * 同来源近期轮次不返回其他用户的记录。
     */
    List<History> history(long user, long source);

    /**
     * 只恢复当前复验人就原问、当期提交时间派发的最近轮次。
     */
    String latestFeedbackReplay(String origin, long actor, LocalDateTime submittedAt);

    /**
     * 轮次列表只加载定位字段。
     */
    record History(String id, String question, String state, LocalDateTime createdAt) {}

    /**
     * 抢占命令键，从并行或网络重试返回原轮次。
     */
    void insert(Input input);

    /**
     * 只读选取按优先级排列的少量候选，避免锁住队列二级索引的扫描范围。
     */
    List<String> candidates();

    /**
     * 按主键加锁并重新验证当前状态，已经被其他消费者锁住的轮次可直接跳过。
     */
    Request next(String id);

    /**
     * 为本次处理或核实领取有代次的租约。
     */
    int claim(String id, int run);

    /**
     * 心跳只续当前代次，过期旧进程不能重新激活租约。
     */
    int renew(String id, int run);

    /**
     * 模型配置、同版索引入口与对话在原轮次第一次冻结。
     */
    int freeze(String id, int run, String input);

    /**
     * 首次选定的历史摘要或确定性回退先于理解和规划节点持久化。
     */
    int freezeSummary(String id, int run, String summary);

    /**
     * 保存每个阶段的理解或重排回执，租约接管不能重复外发。
     */
    int freezeDecision(String id, int run, String path, String decision);

    /**
     * 状态变化只允许属于本次活动且未取消的在途请求。
     */
    int stage(String id, int run, String state);

    /**
     * 等待用户补充时释放当前工作者的处理资格。
     */
    int waitForAnswer(String id, int run, String text);

    /**
     * 原子交付发布依据，不登记任何 JDBC 执行或数据结果。
     */
    int deliverKnowledge(String id, int run, long binding, String signature, String reasoning);

    /**
     * 等待有效期内原轮次恢复并保留当次补充防重键。
     */
    int answer(String id, String command, String answer, String clarifications);

    /**
     * 派发事实在业务数据库执行之前提交，进程接管时不得重复执行。
     */
    int permit(Permit input);

    /**
     * 只接受原执行的第一份完整结果，交付仍受当前代次限制。
     */
    int capture(String id, String execution, String data);

    /**
     * 回读同一轮次真正登记的源执行及已捕获结果。
     */
    Request byExecution(String id, String execution);

    /**
     * 等待核实原 SQL，不释放原执行编号，也不回到 SQL 派发阶段。
     */
    int verifyExecution(String id, int run, String execution);

    /**
     * 暂不可回读原模型节点时释放工作者，数据库时钟控制下一次领取。
     */
    int deferReceipt(String id, int run);

    /**
     * 源会话确已消失且仍未捕获结果，原子结算并释放等价执行占位。
     */
    int finishMissing(String id, int run, String execution);

    /**
     * 原子保存重新授权后的交付时间和状态，说明额度仅用于说明。
     */
    int deliver(String id, int run);

    /**
     * 从该轮独立的说明额度预留本次调用，进程失联也不复用。
     */
    int reserveExplanation(String id, int millis);

    /**
     * 停止待办请求，在途请求仅登记取消，实际 SQL 状态随后回写。
     */
    int cancel(String id);

    /**
     * 普通业务判断使用当前台账阶段。
     */
    default int stop(
            String id, int run, String state, String execution, String diagnostic, String signature, String gapKey) {
        return stopAtPhase(id, run, state, execution, diagnostic, signature, gapKey, null);
    }

    /**
     * 精确记录请求终态和 SQL 的独立结果。
     */
    int stopAtPhase(
            String id,
            int run,
            String state,
            String execution,
            String diagnostic,
            String signature,
            String gapKey,
            String phase);

    /**
     * 回收过期澄清及无法接管的旧格式轮次，当前代次由工作者核实。
     */
    void expire();

    /**
     * 分批从已经提交的失败中领取原请求，历史终态没有该标记。
     */
    List<String> pendingIssueRequests();

    /**
     * 记录已接收的 Outbox 编号，不改变原问更新时刻和终态。
     */
    int markIssueEvent(String id, String event);

    /**
     * 按权威原请求绑定识别待分派事件，不依赖异步载荷声称的来源。
     */
    String issueEventRequest(String event);

    /**
     * 限量结果保留期与请求事实分开。
     */
    void expireResults();
}
