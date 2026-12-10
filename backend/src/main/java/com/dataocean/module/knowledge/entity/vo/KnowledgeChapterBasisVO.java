package com.dataocean.module.knowledge.entity.vo;

import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;

import java.util.List;

/**
 * 办理人在当前章节可核对的治理依据变化。
 *
 * @param documentRevisionId 本次核对使用的正文修订
 * @param fingerprint 可用于确认同一份新依据的指纹，存在阻断时为空
 * @param changes 已核对的新旧引用差异
 * @param blocker 阻止确认章节依据的治理条目，无阻断时为空
 */
public record KnowledgeChapterBasisVO(
        String documentRevisionId, String fingerprint, List<Change> changes, Blocker blocker) {

    /**
     * @param target 源内治理条目身份
     * @param label 章节保存或当前治理确认使用的名称
     * @param previousRevisionId 章节目前的依据版本，新增引用时为空
     * @param currentRevisionId 拟采用的依据版本，移除引用时为空
     */
    public record Change(
            GovernanceTargetVO target, String label, String previousRevisionId, String currentRevisionId) {}

    /**
     * @param target 需要返回治理模块处理的条目
     * @param label 当前用户可见的条目名称
     * @param reason 治理模块给出的受控失败原因
     */
    public record Blocker(GovernanceTargetVO target, String label, String reason) {}
}
