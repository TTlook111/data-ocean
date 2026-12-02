package com.dataocean.module.access.entity.vo;

import com.dataocean.module.iam.entity.vo.ImpactPreviewVO;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * 共享输出规则的核对结果，保留通用签名和汇总，补充问数判定及逐源引用。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public final class OutputRulePreviewVO extends ImpactPreviewVO {

    /**
     * 问数执行器能否识别本次拟保存的限制全文。
     */
    private boolean queryExecutable;

    /**
     * 当前有效引用按数据源归并，同一数据源只出现一次。
     */
    private List<SourceImpact> sources;

    /**
     * 单个数据源的有效个人授权和部门配置，不披露办理人或连接参数。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SourceImpact {

        /**
         * 当前引用源的公开编号和名称。
         */
        private AccessSourceOptionVO source;

        /**
         * 正在生效且实际引用本规则的个人授权笔数。
         */
        private int personalGrants;

        /**
         * 正在生效且实际引用本规则的部门配置数。
         */
        private int departmentConfigurations;
    }
}
