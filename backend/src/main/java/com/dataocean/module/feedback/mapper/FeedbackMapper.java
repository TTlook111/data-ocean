package com.dataocean.module.feedback.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.query.entity.vo.QueryAnswerRefVO;
import com.dataocean.module.query.entity.vo.QuerySourceOptionVO;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 评价事件、摘要和可靠入队的一致性存储。
 */
public interface FeedbackMapper {

    /**
     * 核对原问的最小投影。
     *
     * @param id 事项编号
     * @param question 待校验披露权限的原问
     * @param asker 提问人姓名
     * @param askedAt 提交问数请求的时间
     */
    record MergeQuestion(long id, String question, String asker, LocalDateTime askedAt) {}

    /**
     * 按同源候选和原执行规则批量读取原问。
     */
    List<MergeQuestion> mergeQuestions(
            @Param("ids") List<Long> ids, @Param("source") long source, @Param("signature") String signature);

    /**
     * 关键词命中后只取核权必需的原文，不加载提问人信息。
     *
     * @param id 待核验的事项编号
     * @param question 用于披露校验的完整原问
     */
    record MergeQuestionMatch(long id, String question) {}

    /**
     * 在分页前筛选同源、同规则且原问命中的未结事项。
     */
    List<MergeQuestionMatch> matchingMergeQuestions(long source, String signature, String keyword);

    /**
     * 原始评价及恢复待派发记录所需事实。
     */
    record Event(
            String id,
            long userId,
            String answerId,
            int answerRevision,
            int sequence,
            String previousEventId,
            String action,
            String reason,
            String commandId,
            LocalDateTime occurredAt) {}

    /**
     * 当前摘要引用最后一条真实评价事件。
     */
    record Current(String eventId, String rating, String reason, int version, LocalDateTime updatedAt) {}

    /**
     * 后台事实投影只查基础列。
     */
    record Issue(
            long id,
            long sourceId,
            String sourceName,
            String origin,
            String requestId,
            String status,
            Long assigneeId,
            String assigneeName,
            int version,
            String direction,
            Integer resultVersion,
            Integer verificationVersion,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            String summary,
            int referenceCount,
            /**
             * 当前主事项编号，独立事项为空。
             */
            Long mergedInto,
            /**
             * 当前完成轮次，重开后递增。
             */
            int completionRound,
            /**
             * 当前主事项组是否还存在必要的用户补充。
             */
            boolean pendingSupplement) {}

    /**
     * 写操作按确定的下一版本保存操作与必要核查依据。
     */
    record Activity(
            long issueId,
            int version,
            long actorId,
            String action,
            Long assigneeId,
            String direction,
            String note,
            String rootCause,
            String conclusion) {}

    /**
     * 操作人和负责人使用当前人员名称，历史的人员编号由事件保留。
     */
    record ActivityRow(
            int version,
            String action,
            String actor,
            String assignee,
            String direction,
            String note,
            String rootCause,
            String conclusion,
            LocalDateTime occurredAt,
            Integer taskId,
            Long relatedIssueId,
            int completionRound,
            String closureCode) {}

    /**
     * 已有事项使用的来源是队列内的数据源选项。
     */
    List<QuerySourceOptionVO> issueSources();

    /**
     * 只用于诊断等待超出正常派发窗口的点踩。
     */
    record Backlog(long pending, LocalDateTime oldest) {}

    /**
     * 同一个数据库时刻用于本次评价的发生与接收。
     */
    LocalDateTime now();

    /**
     * 由原回答与最后事件取得当前评价。
     */
    Current current(long user, QueryAnswerRefVO ref);

    /**
     * 以原始点踩事实判断是否已受理。
     */
    boolean received(long user, QueryAnswerRefVO ref);

    /**
     * 同一个回答版本始终关联原事项。
     */
    Long issueId(@Param("ref") QueryAnswerRefVO ref);

    /**
     * 提交时追加事件，不覆盖已经收到的评价历史。
     */
    void append(Event event);

    /**
     * 首次评价在原回答锁下建立摘要。
     */
    void insertCurrent(Event event, String rating);

    /**
     * 当前摘要随已提交事件推进，显式保留撤销版本。
     */
    void updateCurrent(Event event, String rating);

    /**
     * 消费原始事件，业务主键不从通道载荷重建。
     */
    Event event(String id);

    /**
     * 创建待分派事项，来源取自原请求。
     */
    void createIssue(long source, QueryAnswerRefVO ref);

    /**
     * 关联存在即可用原始事项核对入队回执。
     */
    Long linkedIssue(String event);

    /**
     * 每条实际采用的点踩都保留独立关联。
     */
    void link(String event, long issue);

    /**
     * 已有事项接收新证据时只推进版本与时间。
     */
    void touchIssue(long issue);

    /**
     * 先找出所有可能需要复验或结案的事项。实时资格在服务层核对后才进入真正的列表分页。
     */
    List<Issue> verificationCandidates(
            Long source,
            Long issue,
            String origin,
            String keyword,
            String status,
            String assignee,
            List<Long> verifySources,
            boolean canClose);

    /**
     * 正式列表的计数和取数使用同一范围，排序由服务端固定。
     */
    IPage<Issue> list(
            Page<Issue> page,
            Long source,
            Long issue,
            String scope,
            String origin,
            String keyword,
            String status,
            String assignee,
            long actor,
            boolean canAssign,
            boolean canReview,
            List<Long> knowledgeTodoIds,
            List<Long> verificationTodoIds,
            boolean canClose,
            List<Long> questionMatchIds);

    /**
     * 独立打开事项使用同一基础投影。
     */
    Issue issue(long id);

    /**
     * 只从当前源选取近期未结主事项，不读取其他数据源作为候选。
     */
    List<Issue> similarityCandidates(long source, long exclude);

    /**
     * 业务写锁只锁当前事项，主从并发操作由服务层按编号顺序取锁。
     */
    Issue lockIssue(long id);

    /**
     * 分派和转派原子推进版本，仅更新本动作确实改变的责任字段。
     */
    int assign(long id, int version, long assignee, String direction, String status);

    /**
     * 当前负责人核查不改变事项主状态，但推进聚合版本。
     */
    int review(long id, int version, long actor);

    /**
     * 审计和责任变更同事务追加业务历史。
     */
    void appendActivity(Activity event);

    /**
     * 回看最近处理过程，保留已发生的操作顺序。
     */
    List<ActivityRow> activities(long id, boolean includeText);

    /**
     * 核查摘要独立定位最新核查记录，转派后仍保留。
     */
    ActivityRow latestReview(long id, boolean includeText);

    /**
     * 处理结果须建立在当前负责人最近一次分派后的真实核查上。
     */
    boolean hasCurrentReview(long id, long actor);

    /**
     * 沿用真实关联事件读取最近反馈，原因清理后的事件仍可定位。
     */
    List<Event> reports(long id);

    /**
     * 回看首次点踩的实际发生时刻，避免使用延后的入队时间来确定原回答。
     */
    LocalDateTime firstReportAt(long id);

    /**
     * 反馈分派候选人展示所需的字段。
     */
    record HandlerCandidate(long id, String username, String displayName, int version) {}

    /**
     * 候选按当前有效角色筛选，分页发生在权限过滤之后。
     */
    IPage<HandlerCandidate> candidates(Page<HandlerCandidate> page, String pattern);

    /**
     * 按积压点踩补足仅靠租约重投无法覆盖的队列缺口。
     */
    List<String> reconcileCandidates();

    /**
     * 监测已受理但未建立事项关联的积压。
     */
    Backlog backlog();

    /**
     * 已批准的保留策略单独处置原因正文，保留评价事件身份。
     */
    int purgeReasons(LocalDateTime cutoff);
}
