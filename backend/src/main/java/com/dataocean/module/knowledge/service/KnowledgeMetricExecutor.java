package com.dataocean.module.knowledge.service;

import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;

import java.sql.SQLException;
import java.util.List;

/**
 * 知识发布通过问数的受控编译和只读执行通道验算候选依据。独立期望不参与查询。
 */
public interface KnowledgeMetricExecutor {

    /**
     * 审核或回看时核对冻结依据、实际投影与输出限制，不查询业务数据。
     */
    void verify(
            Source source,
            List<Reference> references,
            KnowledgeMetricRuleDTO rule,
            List<OutputRuleVO> limits,
            String... displayedUnits);

    /**
     * 运行时只使用本次候选实际召回的引用，在外发读语句前再次核验执行资格。
     */
    Observation execute(
            Source source,
            List<Reference> references,
            KnowledgeMetricRuleDTO rule,
            List<OutputRuleVO> limits,
            int budgetSeconds,
            Runnable permit)
            throws SQLException;

    /**
     * 本次结构化结果和已绑定参数的 SQL 模板。
     *
     * @param values 业务源返回的实际日期、数值和单位
     * @param statement 只读模板，保留参数占位符
     * @param executionFingerprint 与真实问数相同的编译产物指纹，防止不同条件碰巧同值
     */
    record Observation(KnowledgeMetricValuesDTO values, String statement, byte[] executionFingerprint) {}
}
