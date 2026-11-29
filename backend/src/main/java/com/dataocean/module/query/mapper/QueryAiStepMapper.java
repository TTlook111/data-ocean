package com.dataocean.module.query.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;

/**
 * MySQL 记录本次节点的发起事实，Redis 丢失时不会再次启动原调用。
 */
public interface QueryAiStepMapper {

    /** 只有实际持有当前任务的执行代次能够新登记。 */
    @Insert(
            """
            INSERT IGNORE INTO qry_ai_step(request_id,step)
            SELECT id,#{step} FROM qry_request WHERE id=#{id} AND run_version=#{run}
              AND lease_until>UTC_TIMESTAMP(3) AND cancel_requested=FALSE
            """)
    int issue(String id, int run, String step);

    /**
     * Python 明确拒绝领取时，只撤回仍由当前代次持有的未使用派发登记。
     */
    @Delete(
            """
            DELETE s FROM qry_ai_step s JOIN qry_request r ON r.id=s.request_id
            WHERE s.request_id=#{id} AND s.step=#{step} AND r.run_version=#{run}
              AND r.lease_until>UTC_TIMESTAMP(3) AND r.cancel_requested=FALSE
            """)
    int releaseUnstarted(String id, int run, String step);

    /**
     * 当前有效代次只能回读平台已登记的步骤，包括尚未收到 Python 首发回包的步骤。
     */
    @Select(
            """
            SELECT EXISTS(
                SELECT 1 FROM qry_request r JOIN qry_ai_step s ON s.request_id=r.id
                WHERE r.id=#{id} AND r.run_version=#{run} AND s.step=#{step}
                  AND r.lease_until>UTC_TIMESTAMP(3) AND r.cancel_requested=FALSE
            )
            """)
    boolean canLookup(String id, int run, String step);

    /** 解释执行许可只对应已领取的一次有限解释修订。 */
    @Insert(
            """
            INSERT IGNORE INTO qry_ai_step(request_id,step)
            SELECT request_id,#{step} FROM qry_explanation WHERE request_id=#{id} AND revision=#{revision}
              AND status='GENERATING' AND lease_until>UTC_TIMESTAMP(3)
            """)
    int issueExplanation(String id, int revision, String step);

    /**
     * 解释修订仍被有效领取且步骤已登记时，才允许核实原回执。
     */
    @Select(
            """
            SELECT EXISTS(
                SELECT 1 FROM qry_explanation e JOIN qry_ai_step s ON s.request_id=e.request_id
                WHERE e.request_id=#{id} AND e.revision=#{revision} AND s.step=#{step}
                  AND e.status='GENERATING' AND e.lease_until>UTC_TIMESTAMP(3)
            )
            """)
    boolean canLookupExplanation(String id, int revision, String step);
}
