package com.dataocean.module.knowledge.mapper;

import com.dataocean.module.knowledge.entity.po.KnowledgeReleaseCandidatePO;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex.Chunk;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 构建台账、候选指针、派发租约和固定片段在同一平台库内管理。
 */
public interface KnowledgeBuildMapper {

    /**
     * 实际构建及原始来源和操作身份。
     */
    record Build(
            String id,
            long candidateId,
            String collectionName,
            long sourceId,
            long documentId,
            long requestedBy,
            long authenticationVersion,
            String state,
            String failureCode,
            String dispatchToken,
            LocalDateTime modelClaimedAt,
            LocalDateTime createdAt,
            Integer vectorDimension,
            Integer verifiedChunks) {

        /**
         * 通过构建编号和状态定位执行过程，派发凭据仅供当前租约核验。
         */
        @Override
        public final String toString() {
            return "Build[id=" + id + ", state=" + state + "]";
        }
    }

    /**
     * 只定位当前候选，避免已归档候选被工作者继续处理。
     */
    KnowledgeReleaseCandidatePO candidate(@Param("source") long source, @Param("candidate") long candidate);

    /**
     * 读取本候选固定的已审核题版本。
     */
    List<Long> testRevisions(@Param("candidate") long candidate);

    /**
     * 将构建和候选关联写入同一个用户命令事务。
     */
    void insert(
            @Param("id") String id,
            @Param("candidate") long candidate,
            @Param("collection") String collection,
            @Param("actor") long actor,
            @Param("authentication") long authentication);

    /**
     * 只有准备或失败的现行候选能进入新一代构建。
     */
    int begin(@Param("candidate") long candidate, @Param("build") String build, @Param("version") int version);

    /**
     * 终态回写必须仍属于当前构建代次。
     */
    int end(@Param("candidate") long candidate, @Param("build") String build, @Param("state") String state);

    /**
     * 已取消候选无法继续接收新一轮构建。
     */
    int cancel(@Param("id") long candidate, @Param("version") int version);

    /**
     * 保留已经验证完的历史，只撤销仍处于在途状态的尝试。
     */
    void cancelAttempt(@Param("id") String id);

    /**
     * 固定单个完整章节及其来源映射。
     */
    void addChunk(@Param("build") String build, @Param("part") Chunk part);

    /**
     * 按确切构建代次读取完整片段清单。
     */
    List<Chunk> chunks(@Param("build") String build);

    /**
     * 当前任务和固定归属。
     */
    Build get(@Param("id") String id);

    /**
     * 一次读取同一任务下各候选的构建记录，最新在首位。
     */
    List<Build> history(@Param("task") long task);

    /**
     * 多派发进程只领取当前可用的一条持久记录。
     */
    String next();

    /**
     * 预留有界派发窗口，超时后仍以原编号重新核实。
     */
    void reserve(@Param("id") String id, @Param("token") String token);

    /**
     * 确认仍为原派发者后允许下一轮读取同一任务。
     */
    void postpone(@Param("id") String id, @Param("token") String token);

    /**
     * 同一尝试只领取一次外发资格，Worker 接管不能盲目重发未知模型请求。
     */
    int claimModel(@Param("id") String id);

    /**
     * 旧派发、超时代次及已取消状态均不能提交结果。
     */
    int finish(
            @Param("id") String id,
            @Param("token") String token,
            @Param("state") String state,
            @Param("failure") String failure,
            @Param("dimension") Integer dimension,
            @Param("chunks") Integer chunks,
            @Param("retrieval") String retrieval);
}
