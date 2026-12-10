package com.dataocean.module.model.entity.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 业务节点的模型选择和当前修订。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("mdl_node_assignment")
public class ModelAssignmentPO {

    /**
     * 产品定义的业务节点编码。
     */
    @TableId(type = IdType.INPUT)
    private String nodeCode;

    /**
     * 当前节点要求的模型能力。
     */
    private String capability;

    /**
     * 当前选择的模型编号，空值表示尚未分配。
     */
    private Long modelId;

    /**
     * 节点模型选择的并发版本。
     */
    private int version;
}
