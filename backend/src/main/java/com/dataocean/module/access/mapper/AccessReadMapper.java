package com.dataocean.module.access.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.access.entity.po.AccessGrantPO;
import com.dataocean.module.access.entity.po.AccessRequestPO;
import com.dataocean.module.access.entity.po.DepartmentSourcePO;
import com.dataocean.module.datasource.service.DatasourceDirectory.SourceSummary;
import com.dataocean.module.iam.service.IdentityDirectory.Account;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 访问授权涉及人员、部门和数据源的关联读取及历史写入。
 */
public interface AccessReadMapper {

    /**
     * 确认规则引用的是平台采集目录的实际字段身份。
     */
    boolean knownOutputColumn(@Param("column") long column);

    /**
     * 部门和成员关系的交集历史，用于真实来源而非推断角色授权。
     *
     * @param configurationId 部门配置历史编号
     * @param membershipId 直属关系历史编号
     * @param departmentId 授予的部门
     * @param departmentName 部门当前名称
     * @param userId 实际被授权人员
     * @param sourceId 数据源
     * @param startedAt 同时生效的时间
     * @param endedAt 较早结束时间
     * @param state 当前可用性
     * @param ruleSnapshot 留存配置时的规则
     * @param username 被授权人的登录名
     * @param displayName 被授权人的显示名
     * @param userLifecycle 被授权人当前状态
     * @param userVersion 被授权人的资料版本
     * @param sourceName 当前来源名称
     */
    record DepartmentGrantRow(
            long configurationId,
            long membershipId,
            long departmentId,
            String departmentName,
            long userId,
            long sourceId,
            LocalDateTime startedAt,
            LocalDateTime endedAt,
            String state,
            String ruleSnapshot,
            String username,
            String displayName,
            String userLifecycle,
            int userVersion,
            String sourceName) {}

    /**
     * 本人可回看某次单据实际提交的修订。
     *
     * @param version 原业务版本
     * @param action 实际持久化动作
     * @param actorId 实际经办身份
     * @param createdAt 数据库 UTC 时刻
     */
    record RequestActivityRow(int version, String action, long actorId, LocalDateTime createdAt) {}

    /**
     * 统一授权目录的分页投影，保留装配两类来源需要的事实。
     *
     * @param kind 申请或部门来源
     * @param recordId 授权或部门配置编号
     * @param membershipId 部门成员关系编号，个人来源为零
     * @param departmentId 组织来源所属部门
     * @param departmentName 组织来源名称
     * @param userId 实际被授权人
     * @param sourceId 数据源
     * @param startedAt 实际生效区间起点
     * @param endedAt 来源在平台的结束时刻
     * @param state 用于筛选的实际状态
     * @param ruleSnapshot 部门来源原规则快照
     * @param username 被授权人的登录名
     * @param displayName 被授权人的显示名
     * @param userLifecycle 被授权人当前状态
     * @param userVersion 被授权人的资料版本
     * @param sourceName 当前来源名称
     */
    record GrantDirectoryRow(
            String kind,
            long recordId,
            long membershipId,
            Long departmentId,
            String departmentName,
            long userId,
            long sourceId,
            LocalDateTime startedAt,
            LocalDateTime endedAt,
            String state,
            String ruleSnapshot,
            String username,
            String displayName,
            String userLifecycle,
            int userVersion,
            String sourceName) {}

    /**
     * 一次读取本页个人授权回看所需的申请、实际经办人和来源事实。
     *
     * @param id 个人授权编号
     * @param requestId 原申请编号
     * @param requestVersion 原申请的当前版本
     * @param joint 是否使用联合授权
     * @param applicantId 被授权人编号
     * @param applicantUsername 被授权人登录名
     * @param applicantName 被授权人显示名
     * @param applicantLifecycle 被授权人的当前状态
     * @param applicantVersion 被授权人的资料版本
     * @param handlerId 实际办理人编号
     * @param handlerUsername 实际办理人登录名
     * @param handlerName 实际办理人显示名
     * @param handlerLifecycle 实际办理人当前状态
     * @param handlerVersion 实际办理人资料版本
     * @param sourceId 实际授予的来源编号
     * @param sourceName 当前来源名称
     * @param state 授权当前可用状态
     * @param approvedAt 实际批准时间
     * @param startedAt 个人授权生效时间
     * @param endedAt 个人授权结束时间
     * @param endReason 授权结束原因
     * @param ruleSnapshot 批准时冻结的规则
     */
    record GrantDetails(
            long id,
            long requestId,
            int requestVersion,
            boolean joint,
            long applicantId,
            String applicantUsername,
            String applicantName,
            String applicantLifecycle,
            int applicantVersion,
            Long handlerId,
            String handlerUsername,
            String handlerName,
            String handlerLifecycle,
            Integer handlerVersion,
            long sourceId,
            String sourceName,
            String state,
            LocalDateTime approvedAt,
            LocalDateTime startedAt,
            LocalDateTime endedAt,
            String endReason,
            String ruleSnapshot) {}

    /**
     * 审批队列先限定可见子项，再用相同口径筛选及分页申请。
     */
    Page<AccessRequestPO> requests(
            Page<AccessRequestPO> page,
            @Param("actor") long actor,
            @Param("queue") String queue,
            @Param("source") Long source,
            @Param("state") String state,
            @Param("keyword") String keyword,
            @Param("applicant") String applicant,
            @Param("request") Long request,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);

    /**
     * 保留经办人曾办理某子项的事实，后续补充重提不覆盖。
     */
    void rememberHandler(@Param("item") long item, @Param("actor") long actor, @Param("version") int version);

    /**
     * 读取当前经办人实际办理版本。仅由服务提取该经办人本人的子项。
     */
    List<String> handledSnapshots(@Param("request") long request, @Param("actor") long actor);

    /**
     * 当前人员实际可回看的历史子项。
     */
    List<Long> handledItems(@Param("request") long request, @Param("actor") long actor);

    /**
     * 重提后仍保留任何历史办理事实，禁止重新拆分已办单据。
     */
    boolean hasDecisions(long request);

    /**
     * 核对规则在各数据源的有效引用，部门按配置计数，个人按授权笔数计数。
     */
    List<RuleSourceUse> activeRuleSources(long rule);

    /**
     * 单源影响的数据库投影，合计和明细来自同一份快照。
     *
     * @param sourceId 稳定数据源编号
     * @param sourceName 数据源当前名称
     * @param personalGrants 引用规则的有效个人授权数
     * @param departmentConfigurations 引用规则的有效部门配置数
     */
    record RuleSourceUse(long sourceId, String sourceName, int personalGrants, int departmentConfigurations) {}

    /**
     * 当前申请规则从受约束的关系获取，按办理时选择顺序返回。
     */
    List<Long> itemRules(long id);

    /**
     * 联合申请仍需校验上一批准子项的有效规则引用。
     */
    void addItemRule(@Param("id") long id, @Param("rule") long rule, @Param("position") int position);

    /**
     * 重提和重新核定结束旧待办选择，历史正文继续保留在历史修订。
     */
    void clearItemRules(long id);

    /**
     * 配置区间的规则按关系表获取，正文读取当前共享修订。
     */
    List<Long> departmentRules(long id);

    /**
     * 新区间记录本次配置所确定的规则及顺序。
     */
    void addDepartmentRule(@Param("id") long id, @Param("rule") long rule, @Param("position") int position);

    /**
     * 来源管理员仅能从授权追溯已实际形成来源的子项。
     */
    List<Long> grantedItems(long request);

    /**
     * 候选人列表仅披露当前可审批人员。
     */
    Page<Account> approvers(Page<Account> page, @Param("pattern") String pattern);

    /**
     * 当前可办理资格在锁内与列表使用相同条件。
     */
    boolean eligible(long id);

    /**
     * 责任列表范围包括未配置的已启用来源。
     */
    Page<SourceSummary> responsibilities(
            Page<SourceSummary> page,
            @Param("sourceName") String sourceName,
            @Param("primary") String primary,
            @Param("alternate") String alternate,
            @Param("state") String state);

    /**
     * 仅取正常账号开放的直属归属，恢复待核部和停用源从实时计算排除。
     */
    List<DepartmentSourcePO> departmentSources(long user);

    /**
     * 个人运行时只读取有效来源，不靠前端传递规则或数据源范围。
     */
    List<AccessGrantPO> personalSources(long user);

    /**
     * 按授权历史事实、实际批准人和当前来源状态组合筛选。
     */
    Page<AccessGrantPO> grants(
            Page<AccessGrantPO> page,
            @Param("source") Long source,
            @Param("request") Long request,
            @Param("applicant") String applicant,
            @Param("handler") String handler,
            @Param("state") String state,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);

    /**
     * 过滤原申请授权时，当前本人必须参与同一权威查询。
     */
    Page<AccessGrantPO> userGrants(Page<AccessGrantPO> page, @Param("user") long user, @Param("source") Long source);

    /**
     * 对已分页或已核权的授权编号读取详情，复用现行的联合来源可用条件。
     */
    List<GrantDetails> grantDetails(@Param("ids") List<Long> ids);

    /**
     * 人员、数据源、来源、经办人和日期均作用在实际可见的两类来源上，再统一排序分页。
     */
    Page<GrantDirectoryRow> grantDirectory(
            Page<GrantDirectoryRow> page,
            @Param("source") Long source,
            @Param("request") Long request,
            @Param("grant") Long grant,
            @Param("applicant") String applicant,
            @Param("approver") String approver,
            @Param("origin") String origin,
            @Param("state") String state,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);

    /**
     * 部门配置的历史只与曾在该部门直属任职且实际有重叠区间的记录相交。
     */
    Page<DepartmentGrantRow> departmentGrants(
            Page<DepartmentGrantRow> page,
            @Param("user") Long user,
            @Param("source") Long source,
            @Param("applicant") String applicant,
            @Param("department") String department,
            @Param("state") String state,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until);

    /**
     * 本人历史始终与当前认证账号联检。
     */
    List<RequestActivityRow> activities(@Param("request") long request, @Param("actor") long actor);

    /**
     * 单据元数据仅披露本人主部门名称。
     */
    String requestDepartment(long user);

    /**
     * 退役核对使用该源的开放个人来源数量。
     */
    int grantImpact(long source);

    /**
     * 当前业务时间统一以平台库为准。
     */
    LocalDateTime now();

    /**
     * 在当前审批事务内追加参与人及原业务修订。
     */
    void revision(
            @Param("id") long id,
            @Param("version") int version,
            @Param("action") String action,
            @Param("actor") long actor,
            @Param("snapshot") String snapshot);
}
