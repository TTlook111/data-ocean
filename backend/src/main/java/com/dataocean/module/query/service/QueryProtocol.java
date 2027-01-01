package com.dataocean.module.query.service;

import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO;
import com.dataocean.module.query.entity.vo.QueryAnswerRefVO;
import com.dataocean.module.query.entity.vo.QueryEvidenceVO;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Set;

/**
 * 问数的业务回执、限量结果及经过验证的内部模型协议。
 */
public final class QueryProtocol {

    /**
     * 完成、撤权、取消及失败后均不能继续当前问数轮次。
     */
    static final Set<String> TERMINAL = Set.of(
            "RESULT_DELIVERED",
            "KNOWLEDGE_DELIVERED",
            "PERMISSION_DENIED",
            "OUT_OF_SCOPE",
            "KNOWLEDGE_INSUFFICIENT",
            "RESOURCE_EXCEEDED",
            "TECHNICAL_FAILURE",
            "USER_CANCELLED",
            "WAIT_EXPIRED");

    /**
     * 协议只通过明确的数据形状使用。
     */
    private QueryProtocol() {}

    /**
     * 版本二起共用结构化答复目标。未知协议不得降级为原始问句路径。
     */
    static boolean structured(Integer version) {
        if (version != null
                && version != 2
                && version != 3
                && version != 4
                && version != 5
                && version != 6
                && version != 7) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        return version != null;
    }

    /**
     * 第四版只追加获准发布的名称索引，仍沿用第三版跨阶段调度协议。
     */
    static boolean dispatched(Integer version) {
        return Integer.valueOf(3).equals(version)
                || Integer.valueOf(4).equals(version)
                || Integer.valueOf(5).equals(version)
                || Integer.valueOf(6).equals(version)
                || unified(version);
    }

    /**
     * 先前已经核验的提问、补充与结构化口径。
     */
    public record MemoryTurn(String requestId, String question, String supplement, Plan plan) {}

    /**
     * 原查询接受时间和可披露的近期对话及更早摘要。
     */
    public record Memory(String timeAnchor, List<MemoryTurn> recent, List<MemoryTurn> earlier) {
        /**
         * 只接受本次已经裁剪、冻结且仍可披露的轮次。外部编号不能触发新的历史查询。
         */
        MemoryTurn requireRecent(String requestId) {
            return recent.stream()
                    .filter(turn -> turn.requestId().equals(requestId))
                    .findFirst()
                    .orElseThrow(QueryFailure::knowledge);
        }
    }

    /**
     * Python 在理解阶段固定的上下文引用。平台只校验来源，变更内容交回 Python 绑定。
     *
     * @param requestId 本次授权记忆中的请求标识
     * @param repeat 是否复用原计划
     * @param period 已确认的时间承接方式
     * @param month 原问题中指定的自然月
     * @param grouping 是否沿用原分组
     * @param scope 本轮指代的筛选原话
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TurnLink(
            String requestId, boolean repeat, String period, Integer month, boolean grouping, String scope) {}

    /**
     * 原轮次内一次已接受的澄清。按数组位置确定补充序号，接管不增加序号。
     *
     * @param command 本次补充的幂等编号
     * @param prompt 用户实际回答的追问
     * @param answer 本次原文，不包含更早的补充
     * @param intent 本次统一理解回执，保留可继续使用的实际成员与筛选
     * @param rerank 这一阶段已落盘的重排或回退决定
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Clarification(String command, String prompt, String answer, Intent intent, RerankDecision rerank) {}

    /**
     * 补充理解只接收已核实的目标和此前答复，不接收未经批准的模型猜测。
     *
     * @param goal 上一次已核验的完整目标
     * @param snapshot Python 最近一次返回的完整意图
     * @param answers 本轮已接收的更早答复，最新答复由 question 单独传入
     */
    public record ClarificationContext(QueryGoal goal, List<String> answers, Intent snapshot) {}

    /**
     * 首次派发前固化许可及模型修订，任何凭据都不保存。
     *
     * @param repairRevision 修正节点固定修订，零表示本轮未配置，空值用于旧版已冻结输入
     * @param intentRevision 问题理解节点固定修订，空值仅用于保持升级前旧请求的检索回执
     * @param historySummaryRevision 历史摘要固定修订，零表示没有配置，空值保持旧冻结输入
     * @param historySummary 已持久选定的摘要来源及是否采用模型回包
     * @param rerankRevision 候选重排的固定修订，零或空值表示沿用召回顺序
     * @param rerank 首次理解后的候选排序或回退
     * @param clarifiedRerank 同轮补充后生成的独立顺序
     * @param standaloneRound Python 确认可以独立复验的完整答复序号
     * @param workflowVersion 冻结派发协议，升级前的在途请求沿用旧指纹
     * @param clarifications 原请求内按答复顺序追加的澄清记录
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties({"scopedFollowups", "sharedGoal"})
    public record RunInput(
            String signature,
            Memory memory,
            List<Long> bindings,
            long generationRevision,
            long semanticRevision,
            Long outputRevision,
            Long repairRevision,
            Long intentRevision,
            Long historySummaryRevision,
            SummaryDecision historySummary,
            Long rerankRevision,
            RerankDecision rerank,
            RerankDecision clarifiedRerank,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer standaloneRound,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Clarification> clarifications,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer workflowVersion) {
        /**
         * 用空列表读取旧快照，不改变旧回执形状。
         */
        public RunInput {
            clarifications = clarifications == null ? List.of() : List.copyOf(clarifications);
        }

        /**
         * 旧版冻结输入缺少流程选择，恢复时沿用原规则和回执。
         */
        RunInput(
                String signature,
                Memory memory,
                List<Long> bindings,
                long generationRevision,
                long semanticRevision,
                Long outputRevision,
                Long repairRevision,
                Long intentRevision,
                Long historySummaryRevision,
                SummaryDecision historySummary,
                Long rerankRevision,
                RerankDecision rerank,
                RerankDecision clarifiedRerank) {
            this(
                    signature,
                    memory,
                    bindings,
                    generationRevision,
                    semanticRevision,
                    outputRevision,
                    repairRevision,
                    intentRevision,
                    historySummaryRevision,
                    historySummary,
                    rerankRevision,
                    rerank,
                    clarifiedRerank,
                    null,
                    null,
                    null);
        }
    }

    /**
     * 摘要模型只引用 Java 提供的已核验轮次，内容由源计划组装。
     *
     * @param requestIds 保留的旧轮次编号
     */
    public record HistorySummary(List<String> requestIds) {}

    /**
     * 选定的上下文先落盘，超时后到达的回包不得改变后续节点输入。
     *
     * @param requestIds 实际保留的旧轮次，全部来自冻结历史
     * @param applied 是否采用了通过核对的模型摘要
     */
    public record SummaryDecision(List<String> requestIds, boolean applied) {}

    /**
     * 问题理解节点对聚合结果的排序要求，不携带物理字段。
     *
     * @param order 聚合值方向 ASC、DESC，NONE 代表未要求排序
     * @param limit 需截取的组数，只排序时为空
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Ranking(String order, Integer limit) {}

    /**
     * 仅描述原问中的统计粒度、作用范围和目标单位，不携带物理 SQL。
     *
     * @param kind 请求的聚合语义
     * @param expression 原话证据
     * @param numerator 分子条件类型
     * @param denominator 分母专属的状态限定
     * @param unit 用户明示的输出单位
     */
    public record Requirement(String kind, String expression, String numerator, String denominator, String unit) {}

    /**
     * 一次理解确定答复类型与运算要求，后续规划只负责绑定证据。
     *
     * @param mode 数据、定义或混合问题
     * @param calculations 原问明确要求的计算类别，不能由规划自行降级
     * @param requirement 独立核验的运算角色，旧回执缺省
     */
    public record AnswerIntent(
            AnswerMode mode,
            List<QueryCalculation> calculations,
            @JsonInclude(JsonInclude.Include.NON_NULL) Requirement requirement) {
        /**
         * 保持旧版的构造和回读形状。
         */
        public AnswerIntent(AnswerMode mode, List<QueryCalculation> calculations) {
            this(mode, calculations, null);
        }

        /**
         * 已声明的目标必须完整，不接受空类型或未知运算。
         */
        public AnswerIntent {
            if (mode == null || calculations == null || calculations.size() > QueryCalculation.values().length) {
                throw new IllegalArgumentException("答复目标不完整");
            }
            calculations = List.copyOf(calculations);
        }
    }

    /**
     * 只有纯知识问题可以跳过源端执行。
     */
    public enum AnswerMode {
        /**
         * 需要业务数值。
         */
        DATA,
        /**
         * 只需正式定义。
         */
        KNOWLEDGE,
        /**
         * 同时需要业务数值和同版定义。
         */
        MIXED
    }

    /**
     * 独立于检索扩写的统计目标。物理字段和可执行公式仍由当前发布提供。
     *
     * @param measure 原话中的完整度量短语
     * @param dimension 原话中要求逐组输出的业务维度，不含量词或具体取值
     * @param qualifier 改变目标数值口径的限定原文，不作为行筛选
     * @param subset 占比分子独有的原话，不含总体限定
     * @param weight 明确要求加权平均时的权重名词原文
     * @param ranking 新回执的排行决定，旧回执不含该字段
     * @param memberCount 已选集合的明确成员数，与汇总后截取的组数独立
     * @param population 比例分母对应的总体原文，公共筛选仍由独立条件指定
     * @param axis 时间序列的原文依据，独立于按业务分组的聚合值排名
     * @param whole 明确覆盖全体的原文，与具体筛选值分开核对
     * @param referenceClause 已在本轮原话定位的独立回指前缀
     * @param answer 已核实的答复类型和运算约束，旧任务没有此字段
     * @param filterOnly 只编辑已核验的上轮范围，保留原公式、日期和分组
     * @param link 由 Python 解析的已授权历史引用
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QueryGoal(
            String measure,
            String dimension,
            String qualifier,
            String subset,
            String weight,
            Ranking ranking,
            Integer memberCount,
            String population,
            String axis,
            String whole,
            String referenceClause,
            Boolean filterOnly,
            AnswerIntent answer,
            TurnLink link) {
        /**
         * 尚未固定答复类型的历史意图。
         */
        public QueryGoal(
                String measure,
                String dimension,
                String qualifier,
                String subset,
                String weight,
                Ranking ranking,
                Integer memberCount,
                String population,
                String axis,
                String whole,
                String referenceClause,
                Boolean filterOnly) {
            this(
                    measure,
                    dimension,
                    qualifier,
                    subset,
                    weight,
                    ranking,
                    memberCount,
                    population,
                    axis,
                    whole,
                    referenceClause,
                    filterOnly,
                    null,
                    null);
        }

        /**
         * 兼容尚未声明筛选编辑意图的原始回执。
         */
        public QueryGoal(
                String measure,
                String dimension,
                String qualifier,
                String subset,
                String weight,
                Ranking ranking,
                Integer memberCount,
                String population,
                String axis,
                String whole,
                String referenceClause) {
            this(
                    measure,
                    dimension,
                    qualifier,
                    subset,
                    weight,
                    ranking,
                    memberCount,
                    population,
                    axis,
                    whole,
                    referenceClause,
                    null);
        }

        /**
         * 普通指标不要求额外的总体或时间轴。
         */
        public QueryGoal(
                String measure,
                String dimension,
                String qualifier,
                String subset,
                String weight,
                Ranking ranking,
                Integer memberCount) {
            this(measure, dimension, qualifier, subset, weight, ranking, memberCount, null, null, null, null);
        }

        /**
         * 历史目标缺少独立排行决定，保留其原始序列化形状。
         */
        public QueryGoal(String measure, String dimension, String qualifier, String subset, String weight) {
            this(measure, dimension, qualifier, subset, weight, null, null);
        }
    }

    /**
     * 检索前的问题理解回执，查询计划继续使用原问题和核验后的正式证据。
     *
     * @param retrievalQuery 归一化的业务检索表述
     * @param conditions 原话中的明确业务条件，旧回执可能缺失
     * @param ambiguous 本轮业务条件不能确定时由调用方澄清
     * @param ambiguity 区分指标、排行和业务范围歧义，允许旧回执省略
     * @param scopeReference 用户原话中明确要求沿用的业务维度，可为空
     * @param resolvesClarification 补充节点独立确认原问中被询问的缺项已明确，旧回执可为空
     * @param prompt Python 返回的缺项提示，交付前按输出规则裁剪
     * @param goal 用户明确提出的统计目标，历史回执可缺省
     */
    public record Intent(
            String retrievalQuery,
            List<RequestedTerm> conditions,
            Boolean ambiguous,
            @JsonInclude(JsonInclude.Include.NON_NULL) String ambiguity,
            @JsonInclude(JsonInclude.Include.NON_NULL) String scopeReference,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean resolvesClarification,
            @JsonInclude(JsonInclude.Include.NON_NULL) QueryGoal goal,
            @JsonInclude(JsonInclude.Include.NON_NULL) String prompt,
            @JsonInclude(JsonInclude.Include.NON_NULL) Changes changes) {

        /**
         * 旧请求没有独立变更记录。
         */
        public Intent(
                String retrievalQuery,
                List<RequestedTerm> conditions,
                Boolean ambiguous,
                String ambiguity,
                String scopeReference,
                Boolean resolvesClarification,
                QueryGoal goal,
                String prompt) {
            this(
                    retrievalQuery,
                    conditions,
                    ambiguous,
                    ambiguity,
                    scopeReference,
                    resolvesClarification,
                    goal,
                    prompt,
                    null);
        }

        /**
         * 没有待补项的意图及既有回执不带提示。
         */
        public Intent(
                String retrievalQuery,
                List<RequestedTerm> conditions,
                Boolean ambiguous,
                String ambiguity,
                String scopeReference,
                Boolean resolvesClarification,
                QueryGoal goal) {
            this(retrievalQuery, conditions, ambiguous, ambiguity, scopeReference, resolvesClarification, goal, null);
        }

        /**
         * 保留没有统计目标的既有回执。
         */
        public Intent(
                String retrievalQuery,
                List<RequestedTerm> conditions,
                Boolean ambiguous,
                String ambiguity,
                String scopeReference,
                Boolean resolvesClarification) {
            this(retrievalQuery, conditions, ambiguous, ambiguity, scopeReference, resolvesClarification, null);
        }
        /**
         * 原问的回执没有澄清答复。
         */
        public Intent(
                String retrievalQuery,
                List<RequestedTerm> conditions,
                Boolean ambiguous,
                String ambiguity,
                String scopeReference) {
            this(retrievalQuery, conditions, ambiguous, ambiguity, scopeReference, null);
        }
        /**
         * 已冻结的回执可能已经区分歧义原因，但没有单维度回指。
         */
        public Intent(String retrievalQuery, List<RequestedTerm> conditions, Boolean ambiguous, String ambiguity) {
            this(retrievalQuery, conditions, ambiguous, ambiguity, null);
        }
        /**
         * 已冻结但未区分指标和范围的回执继续可读。
         */
        public Intent(String retrievalQuery, List<RequestedTerm> conditions, Boolean ambiguous) {
            this(retrievalQuery, conditions, ambiguous, null);
        }

        /**
         * 已冻结的旧回执只包含检索表述。
         */
        public Intent(String retrievalQuery) {
            this(retrievalQuery, null, null);
        }
    }

    /**
     * 用户原话的条件，召回证据前使用业务语言。
     *
     * @param phrase 包含肯定或否定语义的完整原话片段
     * @param value 原话中要求包含或排除的值
     * @param field 原话明确提到的业务维度，可为空
     * @param mode INCLUDE 或 EXCLUDE
     * @param source Java 记录的原问或补充来源
     * @param action 补充对用户条件执行 APPEND、REPLACE 或 REMOVE
     * @param replyDimension 由平台按实际追问和当次答复还原的维度，不允许从模型请求中读入
     * @param through 补充原文从开头到本次编辑值或字段末尾的原样前缀
     */
    public record RequestedTerm(
            String phrase,
            String value,
            String field,
            String mode,
            @JsonInclude(JsonInclude.Include.NON_NULL) String source,
            @JsonInclude(JsonInclude.Include.NON_NULL) String action,
            @JsonInclude(JsonInclude.Include.NON_NULL) String through,
            @JsonInclude(JsonInclude.Include.NON_NULL) String replyDimension,
            @JsonInclude(JsonInclude.Include.NON_NULL) String boundary) {
        /** 旧协议无独立的成员边界证据。 */
        public RequestedTerm(
                String phrase,
                String value,
                String field,
                String mode,
                String source,
                String action,
                String through,
                String replyDimension) {
            this(phrase, value, field, mode, source, action, through, replyDimension, null);
        }
        /**
         * 模型只能提交原话，不能自行将短答指定给某一维度。
         */
        public RequestedTerm(
                String phrase, String value, String field, String mode, String source, String action, String through) {
            this(phrase, value, field, mode, source, action, through, null);
        }

        /**
         * 模型及旧回执使用没有来源键的形状。
         */
        public RequestedTerm(String phrase, String value, String field, String mode) {
            this(phrase, value, field, mode, null, null);
        }

        /**
         * 已登记的编辑回执仍可通过完整的原句定位。
         */
        public RequestedTerm(String phrase, String value, String field, String mode, String source, String action) {
            this(phrase, value, field, mode, source, action, null);
        }

        /**
         * Java 按实际发送的原问或补充设置来源。
         */
        RequestedTerm from(String origin) {
            return new RequestedTerm(phrase, value, field, mode, origin, action, through, null, boundary);
        }
    }

    /**
     * 复核可见的已授权发布候选及其排除依据。
     *
     * @param binding 本轮已核验的绑定编号
     * @param ordinal 发布正文片段序号
     * @param reason Java 判定的排除原因
     * @param fixedFilters 发生范围冲突时的已确认固定条件
     * @param evidence 候选的获准证据和执行范围事实
     * @param comparison 使用同一源列规则对固定条件和用户值做的类型化比较
     */
    public record CandidateExclusion(
            String binding,
            int ordinal,
            String reason,
            List<Condition> fixedFilters,
            CandidateEvidence evidence,
            @JsonInclude(JsonInclude.Include.NON_NULL) ConditionComparison comparison) {}

    /**
     * 解释固定规则冲突时，保留对应用户条件和等值事实。
     *
     * @param requested 已核对的用户条件
     * @param equal 固定参数与用户参数在当前源列规则下是否相等
     */
    public record ConditionComparison(Condition requested, boolean equal) {}

    /**
     * 可复核的同名列的物理身份。
     *
     * @param field 模型可见的逻辑表列
     * @param object 对象稳定编号
     * @param generation 对象当前世代
     * @param column 字段稳定编号
     * @param revision 字段修订编号
     */
    public record ColumnIdentity(Field field, String object, long generation, String column, String revision) {}

    /**
     * 独立复核看到参与选路的正式片段和可核对事实。
     *
     * @param snippet 当前允许读取的事实片段和已确认指标
     * @param columns 当前版本实际可用列身份
     * @param observedPlan 已成功编译时的计划，其他候选没有该字段
     * @param actualObjects 已编译语句使用的对象编号
     * @param boundDates 已编译语句实际绑定的日期
     * @param joinKeys 已编译语句真正使用的等值关联键对
     * @param joinAssessment 关联无法编译时，编译器用于判断的已确认关系和日期证据
     */
    public record CandidateEvidence(
            QueryEvidenceSnippetDTO snippet,
            List<ColumnIdentity> columns,
            Plan observedPlan,
            List<String> actualObjects,
            List<String> boundDates,
            List<List<Field>> joinKeys,
            @JsonInclude(JsonInclude.Include.NON_NULL) JoinAssessment joinAssessment,
            @JsonInclude(JsonInclude.Include.NON_NULL) CompiledShape actual) {
        /** 冻结请求及编译前落选项没有新执行回执。 */
        public CandidateEvidence(
                QueryEvidenceSnippetDTO snippet,
                List<ColumnIdentity> columns,
                Plan observedPlan,
                List<String> actualObjects,
                List<String> boundDates,
                List<List<Field>> joinKeys,
                JoinAssessment joinAssessment) {
            this(snippet, columns, observedPlan, actualObjects, boundDates, joinKeys, joinAssessment, null);
        }
    }

    /** 参数位置从一开始，条件下标从零开始，值仍留在已授权的计划内。 */
    public record PredicateUse(Field field, String operator, int source, int position) {}

    /** 只报告实际写入查询的分组、截取、日期轴和条件。 */
    public record CompiledShape(
            List<PredicateUse> predicates, Field axis, Field dimension, String direction, Integer maximum) {}

    /**
     * 未通过编译的关联及其判断上下文。
     *
     * @param reason 关联编译的有限排除原因
     * @param requiredTables 当前计划必须连接的逻辑表
     * @param dateField 用于核对适用期的唯一业务日期列
     * @param dateBounds 用于判断适用期的查询起止日期，单日只保留一次
     * @param relations 当前授权发布中编译器实际考察的关联
     */
    public record JoinAssessment(
            String reason,
            List<String> requiredTables,
            Field dateField,
            List<String> dateBounds,
            List<RelationEvidence> relations) {}

    /**
     * 单条已确认关联及本次实际适用性。
     *
     * @param revision 已确认关联的实际修订
     * @param keys 关系两端的全部等值键对
     * @param rule 确认正文中的规则依据
     * @param usage 确认正文中的适用期及其他适用依据
     * @param applicable 该关联是否覆盖当前查询范围
     * @param validFrom 已确认的最早适用日期，包含当天
     * @param validThrough 已确认的最晚适用日期，包含当天
     */
    public record RelationEvidence(
            String revision,
            List<List<Field>> keys,
            String rule,
            String usage,
            boolean applicable,
            @JsonInclude(JsonInclude.Include.NON_NULL) String validFrom,
            @JsonInclude(JsonInclude.Include.NON_NULL) String validThrough) {}

    /**
     * 供独立复核校验用户范围和选路。
     *
     * @param terms 用户原话中的条件片段
     * @param conditions 由确认依据绑定的用户条件
     * @param excluded 当前比较中未采用的候选原因
     * @param selected 当前已选择候选的可核对事实
     */
    public record SelectionReview(
            List<RequestedTerm> terms,
            List<Condition> conditions,
            List<CandidateExclusion> excluded,
            CandidateEvidence selected) {}

    /**
     * 已受理评价在消费事务内使用的原问归属。
     *
     * @param userId 原提问账号
     * @param sourceId 原问的数据源
     */
    public record FeedbackOrigin(long userId, long sourceId) {}

    /**
     * 当前已获权的内部证据引用，不包含结果行及 SQL 参数。
     */
    public record RatingAnswer(
            QueryAnswerRefVO ref,
            long userId,
            long sourceId,
            String executionId,
            Long bindingId,
            QueryEvidenceVO evidence,
            String usageRefs) {}

    /**
     * 模型只传受控目录的逻辑标识。
     */
    public record Field(String table, String column) {}

    /**
     * 业务值由 JDBC 参数绑定，排除和名单成员标记只由服务端范围核对产生。
     *
     * @param field 同版目录列
     * @param value 核实后的单个参数
     * @param exclude 是否排除此值
     * @param member 是否属于已核实名单，同列成员按集合绑定
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Condition(Field field, String value, Boolean exclude, Boolean member) {
        /**
         * 已有的单值条件不声明集合语义。
         */
        public Condition(Field field, String value, Boolean exclude) {
            this(field, value, exclude, null);
        }

        /**
         * 沿用等值条件的既有回执形状。
         */
        public Condition(Field field, String value) {
            this(field, value, null);
        }

        /**
         * 缺省时使用等值比较。
         */
        public boolean excluded() {
            return Boolean.TRUE.equals(exclude);
        }
    }

    /**
     * 单个已授权正式聚合，字段与日期均要通过原有编译保护。
     *
     * @param metric 指标名
     * @param operation 正式计算方式
     * @param field 度量列
     * @param time 业务日范围
     * @param unit 单位
     * @param filters 固定条件
     */
    public record Operand(
            String metric, String operation, Field field, TimeSelection time, String unit, List<Condition> filters) {}

    /**
     * 有界计算图的单步引用，不接收表达式字符串。
     */
    public record AnalysisStep(String op, int left, Integer right, Integer size) {}

    /**
     * 模型在 Python 中选择的业务运算，Java 只检查执行协议与资源边界。
     */
    public record Program(
            List<String> sources, String period, List<AnalysisStep> steps, int baseline, boolean members) {}

    /**
     * 规划节点只给出运算、业务条件和依据归属。
     */
    public record Plan(
            String decision,
            String clarification,
            String binding,
            String operation,
            String metric,
            String unit,
            List<Field> fields,
            List<Condition> filters,
            TimeSelection time,
            @JsonInclude(JsonInclude.Include.NON_NULL) Grouping grouping,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer section,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer factor,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Operand> operands,
            @JsonInclude(JsonInclude.Include.NON_NULL) Program program) {

        /**
         * 第五版双标量计划没有下游分析步骤。
         */
        public Plan(
                String decision,
                String clarification,
                String binding,
                String operation,
                String metric,
                String unit,
                List<Field> fields,
                List<Condition> filters,
                TimeSelection time,
                Grouping grouping,
                Integer section,
                Integer factor,
                List<Operand> operands) {
            this(
                    decision,
                    clarification,
                    binding,
                    operation,
                    metric,
                    unit,
                    fields,
                    filters,
                    time,
                    grouping,
                    section,
                    factor,
                    operands,
                    null);
        }

        /**
         * 基础查询和旧计划没有计算分支。
         */
        public Plan(
                String decision,
                String clarification,
                String binding,
                String operation,
                String metric,
                String unit,
                List<Field> fields,
                List<Condition> filters,
                TimeSelection time,
                Grouping grouping,
                Integer section,
                Integer factor) {
            this(
                    decision,
                    clarification,
                    binding,
                    operation,
                    metric,
                    unit,
                    fields,
                    filters,
                    time,
                    grouping,
                    section,
                    factor,
                    null);
        }
        /**
         * 章节选择和普通计划不含额外展示倍率。
         */
        public Plan(
                String decision,
                String clarification,
                String binding,
                String operation,
                String metric,
                String unit,
                List<Field> fields,
                List<Condition> filters,
                TimeSelection time,
                Grouping grouping,
                Integer section) {
            this(
                    decision,
                    clarification,
                    binding,
                    operation,
                    metric,
                    unit,
                    fields,
                    filters,
                    time,
                    grouping,
                    section,
                    null);
        }
        /**
         * 数据计划不携带知识答复的章节定位。
         */
        public Plan(
                String decision,
                String clarification,
                String binding,
                String operation,
                String metric,
                String unit,
                List<Field> fields,
                List<Condition> filters,
                TimeSelection time,
                Grouping grouping) {
            this(decision, clarification, binding, operation, metric, unit, fields, filters, time, grouping, null);
        }

        /**
         * 保留已落盘的单值、明细及时间分组计划的形状。
         */
        public Plan(
                String decision,
                String clarification,
                String binding,
                String operation,
                String metric,
                String unit,
                List<Field> fields,
                List<Condition> filters,
                TimeSelection time) {
            this(decision, clarification, binding, operation, metric, unit, fields, filters, time, null);
        }

        /**
         * 允许已有的不带时间维度的计划和验收用例继续使用。
         */
        public Plan(
                String decision,
                String clarification,
                String binding,
                String operation,
                String metric,
                String unit,
                List<Field> fields,
                List<Condition> filters) {
            this(decision, clarification, binding, operation, metric, unit, fields, filters, null);
        }
    }

    /**
     * 按已确认的一个业务维度聚合，并在需要时限制聚合后的行数。
     *
     * @param field 参与分组并返回给用户的已确认目录列
     * @param order 聚合值升降序，未指定时按维度值排序
     * @param limit 聚合和排序之后取前几组，未指定时沿用查询结果上限
     */
    public record Grouping(Field field, String order, Integer limit) {}

    /**
     * 绑定可信目录的业务日期，默认标识由 Java 计算。
     */
    public record TimeSelection(Field field, String mode, String start, String end, Boolean defaulted) {}

    /**
     * 独立校验节点的有限判断。
     */
    public record Check(String decision) {}

    /**
     * 持久化的完整执行关联和列血缘用于结果复检。
     */
    public record Reasoning(
            QueryEvidenceVO evidence,
            String sql,
            List<Field> projection,
            List<String> modelRevisions,
            Plan plan,
            Long configuration,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean includeDefinition) {
        /**
         * 旧版及独立知识答复无需额外披露混合问题的章节。
         */
        public Reasoning(
                QueryEvidenceVO evidence,
                String sql,
                List<Field> projection,
                List<String> modelRevisions,
                Plan plan,
                Long configuration) {
            this(evidence, sql, projection, modelRevisions, plan, configuration, null);
        }
    }

    /**
     * 强一致召回验证使用冻结摘要。
     */
    public record Fragment(int ordinal, String digest) {}

    /**
     * 发布候选和向量模型身份必须与命中代次一致。
     */
    public record Index<M>(
            String binding,
            String candidate,
            String revision,
            String fingerprint,
            String collection,
            List<Fragment> fragments,
            M embedding) {}

    /**
     * 索引只回已核验的编号及摘要。
     */
    public record Hit(String binding, int ordinal, String digest) {}

    /**
     * 模型仅返回原候选的排列，业务端在应用之前核对完整性。
     *
     * @param order 各候选在召回列表中的零起始位置
     */
    public record RerankOrder(List<Integer> order) {}

    /**
     * 进入后续规划前固定同一候选集合。恢复时用摘要和身份重新核对。
     *
     * @param hits 本阶段采用的完整候选次序
     * @param applied 是否采用了有效重排结果
     */
    public record RerankDecision(List<Hit> hits, boolean applied) {}

    /**
     * Python 核实的本轮时间依据、粒度、单位和输出用途，平台仅转交。
     *
     * @param period 日期来源
     * @param grain 时间展示
     * @param span 原文依据
     * @param start 起始日
     * @param end 结束日
     * @param unit 请求单位
     * @param output 输出用途
     */
    public record Changes(
            String period,
            String grain,
            String span,
            String start,
            String end,
            String unit,
            String output,
            @JsonInclude(JsonInclude.Include.NON_NULL) String operand,
            @JsonInclude(JsonInclude.Include.NON_NULL) Program program,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Reset> resets) {
        /**
         * 已冻结的旧操作不引入新字段。
         */
        public Changes(
                String period,
                String grain,
                String span,
                String start,
                String end,
                String unit,
                String output,
                String operand) {
            this(period, grain, span, start, end, unit, output, operand, null, null);
        }
    }
    /** 结构化历史撤销动作及本轮原文依据，Java 不解释操作内容。 */
    public record Reset(String target, String phrase) {}
    /** 第七版只接受语义引擎回执，早期任务继续使用各自受理版本。 */
    static boolean unified(Integer version) {
        return Integer.valueOf(7).equals(version);
    }
}
