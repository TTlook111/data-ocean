package com.dataocean.module.query.mapper;


/**
 * MySQL 记录本次节点的发起事实，Redis 丢失时不会再次启动原调用。
 */
public interface QueryAiStepMapper {

    /**
     * 只有实际持有当前任务的执行代次能够新登记。
     */
    int issue(String id, int run, String step);

    /**
     * Python 明确拒绝领取时，只撤回仍由当前代次持有的未使用派发登记。
     */
    int releaseUnstarted(String id, int run, String step);

    /**
     * 当前有效代次只能回读平台已登记的步骤，包括尚未收到 Python 首发回包的步骤。
     */
    boolean canLookup(String id, int run, String step);

    /**
     * 解释执行许可只对应已领取的一次有限解释修订。
     */
    int issueExplanation(String id, int revision, String step);

    /**
     * 解释修订仍被有效领取且步骤已登记时，才允许核实原回执。
     */
    boolean canLookupExplanation(String id, int revision, String step);
}
