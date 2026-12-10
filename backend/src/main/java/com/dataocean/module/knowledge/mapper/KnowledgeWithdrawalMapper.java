package com.dataocean.module.knowledge.mapper;

import com.dataocean.module.governance.service.GovernanceKnowledgeProgress.Target;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 保存撤下批次与冻结成员，原绑定和修订继续可追溯。
 */
public interface KnowledgeWithdrawalMapper {

    /**
     * @param id 撤下批次编号
     * @param reason 本次整批退出的实际依据
     * @param withdrawnBy 正式办理人
     * @param withdrawnAt 实际提交时间
     */
    record Batch(long id, String reason, long withdrawnBy, LocalDateTime withdrawnAt) {}

    /**
     * @param bindingId 原正式绑定
     * @param title 当次冻结的发布名称
     * @param revision 当次退出的文档修订
     * @param depth 相对目标的最短引用距离
     */
    record Member(long bindingId, String title, int revision, int depth) {}

    /**
     * 记录一次整批处理的统一原因和可信命令。
     */
    void create(
            @Param("id") long id,
            @Param("source") long source,
            @Param("target") long target,
            @Param("reason") String reason,
            @Param("actor") long actor,
            @Param("command") String command);

    /**
     * 同批成员由提交核对的闭包确定，每个绑定最多退出一次。
     */
    void add(@Param("id") long id, @Param("binding") long binding, @Param("depth") int depth);

    /**
     * 保留原绑定指针时仍实时判断退出事实。
     */
    boolean withdrawn(long binding);

    /**
     * 同源回看某绑定退出时的完整记录。
     */
    Batch forBinding(@Param("source") long source, @Param("binding") long binding);

    /**
     * 订阅历史的用户只取得已保存的名称和实际修订。
     */
    List<Member> members(long id);

    /**
     * 知识回写必须有这一实际治理目标在某次正式退出范围中的依据。
     */
    Long withdrawalFor(@Param("source") long source, @Param("target") Target target);

    /**
     * 新依据已写入生效指针但索引仍待核实时，来源事项继续等待正式结果。
     */
    boolean pendingKnowledge(@Param("source") long source, @Param("target") Target target);
}
