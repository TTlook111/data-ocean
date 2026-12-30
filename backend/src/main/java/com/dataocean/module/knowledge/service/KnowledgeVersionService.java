package com.dataocean.module.knowledge.service;

import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeVersionPauseDTO;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 正式知识的使用资格、当前绑定与版本限制。
 */
public interface KnowledgeVersionService {

    /**
     * 暂停整个当前单文档范围，保留原版本和索引。
     */
    MutationVO pause(long source, long id, String command, KnowledgeVersionPauseDTO input);

    /**
     * 新问数选择向量模型仍可调用的当前生效绑定。
     * 反馈回看会捕获旧绑定等业务拒绝并裁剪结果，拒绝仍向调用方抛出，不将外层事务标记为回滚。
     */
    Binding requireForQuery(long sourceId, long id);

    /**
     * 历史问数口径只复用仍生效的知识及依赖，原模型的启停只影响新的向量调用。
     */
    Binding requireCurrentEvidenceForQuery(long sourceId, long id);

    /**
     * 复核已冻结或已执行的确切绑定，兼容普通切版后仍有效的原知识组合。
     * 调用方须先以本轮权威快照或真实执行记录证明绑定归属。新向量调用另行核验模型启停。
     */
    Binding requirePinnedForQuery(long sourceId, long id);

    /**
     * 按原绑定续作资格核对整套依赖，并返回其中本次已验证的主文档引用正文。
     */
    PinnedEvidence readPinnedEvidenceForQuery(long sourceId, long id);

    /**
     * 只允许用已登记在审核题目上的原始轮次读取隔离候选，浏览器不能指定候选编号。
     */
    PinnedEvidence validationEvidence(long sourceId, String request);

    /**
     * 本次权威核对中读取的主文档事实，仅在当前同步读取边界内使用。
     *
     * @param source 主文档所属来源的当前目录上下文
     * @param binding 本轮已冻结且通过当前使用控制的绑定
     * @param facts 主文档固定引用及对应的已核对正文
     */
    record PinnedEvidence(Source source, Binding binding, Map<Reference, GovernanceFactVO> facts) {}

    /**
     * 以反馈记录中的复验人复核查询资格，结案人的会话仅用于结案授权。
     */
    void requireForFeedbackReplay(long verifier, long sourceId, long id);

    /**
     * 办理和续作检查路径来源及同一实际在用绑定。
     */
    Binding current(long source, long id);

    /**
     * 恢复验证可以针对手动暂停的范围，其他治理禁止和结构或模型限制依然生效。
     */
    void requireBasis(Source source, Binding binding);

    /**
     * 暂停随发布范围生效，即使同一范围切换正式版本也保持限制。
     */
    boolean isPaused(long scope);

    /**
     * 已撤下只影响历史中确切的绑定。
     */
    boolean isWithdrawn(long binding);

    /**
     * 使用控制的表单和写操作同时核验页面、正文及源访问。
     */
    void requireOperator(long source);

    /**
     * 同源绑定及对应发布、文档和真实索引位置。
     */
    record Binding(
            long id,
            long scopeId,
            long sourceId,
            long taskId,
            long candidateId,
            long documentId,
            long documentRevisionId,
            int revision,
            String title,
            String buildId,
            String validationId,
            long embeddingRevisionId,
            Long previousBindingId,
            Long activeBindingId,
            String collectionName,
            long publishedBy,
            LocalDateTime createdAt,
            LocalDateTime verifiedAt,
            long bindingEpoch) {}
}
