package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 只定位可能可引用的治理目标，业务资格由治理服务继续复核。
 */
public interface GovernanceKnowledgeMapper {

    /**
     * 当前确认记录的稳定目标。
     */
    record Ref(long objectId, String kind, long targetId) {}

    /**
     * 按数据源、类型及名称读取确认身份，关键字先于分页生效。
     */
    @Select(
            """
            SELECT f.object_id, f.kind, f.target_id FROM (
                SELECT i.object_id, i.kind, i.target_id
                FROM gov_item i
                JOIN gov_item_revision r ON r.id=i.last_confirmed_revision_id
                JOIN ds_object_revision o ON o.id=r.object_revision_id
                LEFT JOIN ds_column_revision col ON col.id=r.column_revision_id
                WHERE i.source_id=#{source} AND i.head_revision_id=i.last_confirmed_revision_id
                  AND (#{keyword} IS NULL OR LOCATE(LOWER(#{keyword}), LOWER(CONCAT_WS(' ',
                    CONCAT_WS('.',NULLIF(o.namespace,''),o.source_name,col.source_name),
                    JSON_UNQUOTE(JSON_EXTRACT(r.content,'$.businessName'))))) > 0)
                UNION ALL
                SELECT c.object_id, c.kind, c.id AS target_id
                FROM gov_discovery_candidate c JOIN gov_discovery_revision r
                  ON r.candidate_id=c.id AND r.version=c.version AND r.state='CONFIRMED'
                WHERE c.source_id=#{source}
                  AND (#{keyword} IS NULL OR LOCATE(LOWER(#{keyword}),
                    LOWER(JSON_UNQUOTE(JSON_EXTRACT(r.content,'$.name')))) > 0)
            ) f
            WHERE (#{kind} IS NULL OR f.kind=#{kind})
              AND (#{object} IS NULL OR f.object_id=#{object})
            ORDER BY f.kind, f.object_id, f.target_id
            """)
    Page<Ref> confirmed(
            Page<Ref> page,
            @Param("source") long source,
            @Param("kind") String kind,
            @Param("object") Long object,
            @Param("keyword") String keyword);
}
