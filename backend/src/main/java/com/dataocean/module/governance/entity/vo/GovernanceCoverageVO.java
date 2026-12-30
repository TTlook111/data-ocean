package com.dataocean.module.governance.entity.vo;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 当前可见修订的适用性与关键缺项，独立于确认记录和发布结果。
 */
@Data
@AllArgsConstructor
public class GovernanceCoverageVO {

    /**
     * 本次读取的确切修订，未保存时为空。
     */
    private String revisionId;

    /**
     * 阻止内容确认的必要项。
     */
    private List<String> missing;

    /**
     * 按已核实业务角色或物理类型排除的空项。
     */
    private List<String> notApplicable;
}
