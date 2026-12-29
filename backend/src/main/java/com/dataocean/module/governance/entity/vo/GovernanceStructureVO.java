package com.dataocean.module.governance.entity.vo;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 固定对象修订上的技术约束，不能作为已确认的业务去重或空值规则。
 */
@Data
@AllArgsConstructor
public class GovernanceStructureVO {

    /**
     * 原生主键成员，按声明顺序排列。
     */
    private List<String> primaryKey;

    /**
     * 能完整定位列的唯一索引，各组成员不可拆分。
     */
    private List<List<String>> uniqueKeys;

    /**
     * 当前列是否允许空值，表说明不提供单列约束。
     */
    private Boolean nullable;
}
