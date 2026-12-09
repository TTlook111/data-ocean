package com.dataocean.module.governance.service;

import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.vo.GovernanceFactOptionVO;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;

import java.util.List;
import java.util.Map;

/**
 * 知识模块只通过此契约检查治理确认及当前可用性。
 */
public interface GovernanceKnowledgeService {

    /**
     * 按已确认身份分页并给出实际可选择的状态。
     */
    PageVO<GovernanceFactOptionVO> list(Source source, String kind, Long object, String keyword, PageQuery query);

    /**
     * 依据当前成功目录回读实际确认，失败时不给出可纳入结果。
     */
    GovernanceFactVO require(Source source, GovernanceTarget target);

    /**
     * 在一次文档核对中读取各个治理确认，共用同一来源目录与条目上下文。
     */
    Map<GovernanceTarget, GovernanceFactVO> requireAll(Source source, List<GovernanceTarget> targets);

    /**
     * 仅供回退比对确切治理和结构身份。现行禁止仍由生产门禁执行。
     */
    GovernanceFactVO requireRollbackBasis(Source source, GovernanceTarget target);
}
