package com.dataocean.module.model.mapper;

import com.dataocean.module.model.entity.dto.ModelCallFinishDTO;


/**
 * 在平台库按单次提供方请求登记与更新回执。
 */
public interface ModelCallReceiptMapper {

    /**
     * 节点及修订能力相符才登记，回执重传不改写首次时间。
     */
    void start(String id, String module, String originId, String node, long revision);

    /**
     * 校验同一标识重传时仍属于原业务节点和快照。
     */
    Identity identity(String id);

    /**
     * 只接收首个及时结果。截止后自动归待核查，保留已对账的历史边界。
     */
    int finish(String id, ModelCallFinishDTO result);

    /**
     * 登记后固定的业务身份及配置修订。
     *
     * @param moduleCode 来源业务模块
     * @param originId 发出模型请求的业务任务
     * @param nodeCode 实际执行节点
     * @param modelRevisionId 当次使用的不可变配置修订
     */
    record Identity(String moduleCode, String originId, String nodeCode, long modelRevisionId) {}
}
