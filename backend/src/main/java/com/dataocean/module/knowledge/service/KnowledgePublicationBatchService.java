package com.dataocean.module.knowledge.service;

import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeBatchPublishDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeBatchSelectionDTO.Member;
import com.dataocean.module.knowledge.entity.vo.KnowledgePublicationBatchVO.Preview;
import com.dataocean.module.knowledge.entity.vo.KnowledgePublicationBatchVO.Result;

import java.util.List;

/**
 * 知识发布批次对页面和反馈办理公开的核对、切换与回看能力。
 */
public interface KnowledgePublicationBatchService {

    /**
     * 核对同源候选的整批发布条件并返回确认依据。
     */
    Preview preview(long sourceId, List<Member> requested);

    /**
     * 依据确认凭据提交整批发布，并返回原命令的发布回执。
     */
    MutationVO publish(long sourceId, String command, KnowledgeBatchPublishDTO input);

    /**
     * 核实已提交批次的实际生效结果。
     */
    void verifyCommitted(long source, long id);

    /**
     * 对待核实发布重新核对实际指针并保留命令回执。
     */
    MutationVO reconcile(long source, long id, String command);

    /**
     * 回看原发布批次和各成员当前的生效状态。
     */
    Result result(long source, long id);

    /**
     * 从确切的发布绑定定位其原批次。
     */
    Result forBinding(long source, long id);

    /**
     * 从问题绑定或恢复生效的绑定追溯原回退批次。
     */
    Result rollbackForBinding(long source, long id);
}
