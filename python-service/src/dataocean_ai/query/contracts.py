"""
问数内部 API 与模型适配共用的结构化传输契约。
"""

from typing import Annotated, Literal

from pydantic import (
    BaseModel,
    BeforeValidator,
    ConfigDict,
    Field,
    SerializerFunctionWrapHandler,
    StrictInt,
    field_validator,
    model_serializer,
)
from pydantic.json_schema import SkipJsonSchema

from dataocean_ai.adapters.chat import (
    ChatConfiguration,
    ModelConfiguration,
    RerankProtocol,
)
from dataocean_ai.knowledge.index import Verified
from dataocean_ai.query.analysis import Program
from dataocean_ai.semantics import SemanticCatalog

Identity = Annotated[str, Field(pattern=r"^[0-9]{1,19}$")]

# 排序前允许更宽的命中集合。规划仍只接收 Java 核验后选出的有限证据。
MAX_RECALL_HITS = 12
MAX_PLAN_EVIDENCE = 8


class RevisionReference(BaseModel):
    """
    回读使用原调用指纹所需的固定模型配置，无需模型凭据。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 原轮次使用的不可变模型修订。
    revision_id: Identity = Field(alias="revisionId")
    # 子类按节点限定可用协议。
    protocol: str
    # 原调用地址仅用于匹配指纹。
    endpoint: str
    # 原调用的服务端模型名称。
    model_name: str = Field(alias="modelName")


class EmbeddingRevisionReference(RevisionReference):
    """
    向量召回按原索引配置核验对应的模型修订。
    """

    # 向量召回只接受已实现的 Embedding 协议。
    protocol: Literal["OPENAI_EMBEDDINGS"]


class Index(BaseModel):
    """
    只接受 Java 已核验的正式索引身份和固定片段列表。
    """

    model_config = ConfigDict(hide_input_in_errors=True)
    # 当前生效的知识发布绑定。
    binding: Identity
    # 构建该索引的候选版本。
    candidate: Identity
    # 已发布的文档修订。
    revision: Identity
    # 同版索引的构建输入指纹。
    fingerprint: str = Field(pattern=r"^[0-9a-f]{64}$")
    # 本轮可检索的实际集合。
    collection: str = Field(pattern=r"^[A-Za-z][A-Za-z0-9_]{1,95}$")
    # 获准召回的片段序号与摘要。
    fragments: list[Verified] = Field(min_length=1, max_length=12)
    # 当前索引绑定的向量模型配置或修订引用。
    embedding: ModelConfiguration | EmbeddingRevisionReference = Field(repr=False)


class Retrieval(BaseModel):
    """
    使用同一个获准问题在有限的已发布代次中检索。
    """

    model_config = ConfigDict(hide_input_in_errors=True)
    # 包含有界的原问、补充、上轮检索上下文及模型整理表述。
    question: str = Field(min_length=1, max_length=2600, repr=False)
    # 本次检索已授权的索引范围。
    indexes: list[Index] = Field(min_length=1, max_length=256)
    # 检索剩余预算，单位为秒。
    remainingSeconds: int = Field(ge=1, le=120)  # noqa: N815


class Hit(BaseModel):
    """
    返回可回读的片段证明，正文仍使用 MySQL 固定快照。
    """

    # 命中片段所属的发布绑定。
    binding: Identity
    # 该片段在本版文档中的位置。
    ordinal: int
    # 核对片段内容一致性的摘要。
    digest: str


class Column(BaseModel):
    """
    模型只使用服务端提供的逻辑表名和列名。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    # 授权目录中的物理表标识。
    table: str = Field(min_length=1, max_length=80)
    # 该表中已核对的物理列名。
    column: str = Field(min_length=1, max_length=80)


class Condition(BaseModel):
    """
    业务值由 JDBC 参数化绑定。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    # 筛选条件绑定的实际列。
    field: Column
    # 待绑定的原始参数，保留编码格式。
    value: str = Field(min_length=1, max_length=120)
    # 排除只用于交给复核的实际条件。
    exclude: bool | None = None
    # 集合身份只由本地绑定节点写入，模型不能选择集合运算。
    member: SkipJsonSchema[bool | None] = None

    @model_serializer(mode="wrap")
    def keep_shape(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        没有集合身份的旧条件保持原始指纹。
        """
        data = handler(self)
        if self.member is None:
            data.pop("member", None)
        return data


class TimeSelection(BaseModel):
    """
    日口径只能绑定已确认的实际业务日期，默认值依据冻结锚点计算。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    # 统计窗口使用的业务日期列。
    field: Column
    # 趋势按日期升序，显式倒序独立于聚合值的排名。
    mode: Literal[
        "DAY", "TREND", "TREND_DESC", "RANGE", "MONTH_COMPARE", "SNAPSHOT", "VERSION", "DELTA"
    ]
    # 已确定的起始业务日。
    start: str | None = Field(default=None, min_length=10, max_length=10)
    # 已确定的结束业务日。
    end: str | None = Field(default=None, min_length=10, max_length=10)
    # 标识是否采用已约定的默认窗口。
    defaulted: bool | None = None


class Grouping(BaseModel):
    """
    一个已确认的业务分组列，以及对分组后的聚合值进行排序和截取的提议。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    # 组名随实际聚合结果交付，字段必须出自相同的已发布片段。
    field: Column
    # 排序针对聚合值，省略时由执行端按维度值稳定排序。
    order: Literal["ASC", "DESC"] | None = None
    # 仅在用户明确要取前几组时填写，该上限与 Java 结果容量一致。
    limit: int | None = Field(default=None, ge=1, le=2000)


class ExpressionSelection(BaseModel):
    """
    模型只选择已有表达式和展示维度，不能提交运算或自造字段列表。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)
    # 无匹配口径与用户缺少必要条件必须分开。
    decision: Literal["READY", "NO_KNOWLEDGE", "DENIED", "OUT_OF_SCOPE", "CLARIFY"]
    # 仅在当前候选列表内有效的零起始序号。
    index: StrictInt | None = Field(default=None, ge=0)
    # 用户真正需要补充的内容，不含内部推理。
    clarification: str | None = Field(default=None, min_length=1, max_length=180)
    # 只允许复述当前定义中唯一的固定限制，不传入任意值。
    covered: bool = False
    # 只引用已授权的输出维度序号，方向和组数从原始意图绑定。
    groupIndex: StrictInt | None = Field(default=None, ge=0)  # noqa: N815


# 临时度量只能在受权的确定性路径出现。
FIELD_OPS = frozenset(
    ("FIELD_SUM", "FIELD_AVG", "FIELD_MIN", "FIELD_MAX", "FIELD_COUNT", "FIELD_COUNT_DISTINCT")
)


class Operand(BaseModel):
    """
    已发布的独立标量输入，禁止自由连接或嵌套子查询。
    """

    model_config = ConfigDict(strict=True, extra="forbid")
    # 同一发布下的正式名称。
    metric: str = Field(min_length=1, max_length=120)
    # 只能使用已支持的单列聚合。
    operation: Literal["SUM", "COUNT_DISTINCT"]
    # 已确认的度量列。
    field: Column
    # 业务日期与时间窗口。
    time: TimeSelection
    # 固定单位。
    unit: str = Field(min_length=1, max_length=32)
    # 各自的正式限制。
    filters: list[Condition] = Field(max_length=8)


class Plan(BaseModel):
    """
    结构化提议不包含原始 SQL 或任何业务库实际结果。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    # 本轮规划的执行、澄清或停止决定。
    decision: Literal[
        "READY",
        "CLARIFY",
        "DENIED",
        "NO_KNOWLEDGE",
        "OUT_OF_SCOPE",
        "KNOWLEDGE",
        "UNSUPPORTED_PRODUCT",
        "UNSUPPORTED_AVERAGE",
        "UNSUPPORTED_DIVISION",
        "UNSUPPORTED_TENTHS",
        "UNSUPPORTED_PERCENT",
        "UNSUPPORTED_PARALLEL",
        "MISSING_SHARE_EXCLUSION",
        "MISSING_SHARE_UNION",
        "MISSING_SHARE_BASE",
        "MISSING_ROW_GRAIN",
        "MISSING_WEIGHT_BASIS",
        "MISSING_UNIT_SCALE",
        "MISSING_SUM_GRAIN",
    ]
    # 知识答复只选择发布章节，模型不得返回自拟正文。
    section: StrictInt | None = Field(default=None, ge=0, le=11)
    # 仍需用户明确的业务范围。
    clarification: str | None = Field(default=None, max_length=180)
    # 计划绑定的获准知识版本。
    binding: Identity | None = None
    # 由正式定义支持的查询操作。
    operation: (
        Literal[
            "COUNT_DISTINCT",
            "SUM",
            "FIELD_SUM",
            "FIELD_AVG",
            "FIELD_MIN",
            "FIELD_MAX",
            "FIELD_COUNT",
            "FIELD_COUNT_DISTINCT",
            "ANALYSIS",
            "STATE_END",
            "STATE_AVG",
            "TOTAL_RATIO",
            "TOTAL_DIFFERENCE",
            "SUM_DIFFERENCE",
            "SUM_PRODUCT",
            "SUM_PER_DISTINCT",
            "SUM_RATIO",
            "COUNT_SHARE",
            "EXPRESSION",
            "VALUES",
        ]
        | None
    ) = None
    # 要核实的指标名称。
    metric: str | None = Field(default=None, max_length=120)
    # 交付结果使用的已确认计量单位。
    unit: str | None = Field(default=None, max_length=32)
    # 实际参与运算或投影的列。
    fields: list[Column] = Field(default_factory=list, max_length=4)
    # 按物理列和原值核实的筛选条件。
    filters: list[Condition] = Field(default_factory=list, max_length=8)
    # 已核对的业务日期及窗口。
    time: TimeSelection | None = None
    # 业务维度分组与日期范围分别表达，旧计划可省略分组。
    grouping: Grouping | None = None
    # 操作数只能由确定性引擎依据已确认的输入构造。
    operands: SkipJsonSchema[list[Operand] | None] = Field(default=None, min_length=1, max_length=4)
    # 规划模型只能通过结构化意图提议运算，不允许物理提案携带计算图。
    program: SkipJsonSchema[Program | None] = None
    # 只允许 Python 根据确认目标生成展示倍率，不能通过模型指令变更。
    factor: SkipJsonSchema[Literal[10, 100] | None] = None

    @model_serializer(mode="wrap")
    def keep_legacy_plan_shape(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        旧计划省略新增字段，以保留检查点中的原请求指纹。
        """
        data = handler(self)
        if self.program is None:
            # 旧计划不得因可选属性变化改变指纹。
            data.pop("program", None)
        if self.operands is None:
            # 不改变普通和旧计划的结构。
            data.pop("operands", None)
        if self.factor is None:
            data.pop("factor", None)
        if self.section is None:
            data.pop("section", None)
        if self.grouping is None:
            # 无业务维度分组时序列化和历史计划一致。
            data.pop("grouping", None)
        return data


# 独立复核和各项局部复核共用一组封闭状态。
CheckDecision = Literal["ALLOW", "DENY", "INSUFFICIENT", "MISMATCH"]


class Check(BaseModel):
    """
    独立节点对提议或实际输出语义使用封闭状态。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 本次独立核验的处置决定。
    decision: CheckDecision


class PlanAudit(BaseModel):
    """
    分项复核共用日期、范围、指标与发布依据的判断，任意一项未通过都不能派发。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 新日期或原日期窗口是否与原话相符。
    period: CheckDecision
    # 用户限制、指标固定条件与全量说明是否全部落实。
    filters: CheckDecision
    # 本轮指标、单位、运算和结果粒度。
    metric: CheckDecision
    # 发布选取、实际物理关系、证据和其他复核项。
    evidence: CheckDecision

    def verdict(self) -> Check:
        """
        外部模型的任意一项否决都要保留，只有完整的正向证据可以放行。
        """
        states = set(self.model_dump().values())
        for state in ("DENY", "MISMATCH", "INSUFFICIENT"):
            if state in states:
                return Check(decision=state)
        return Check(decision="ALLOW")


class ReferenceAudit(PlanAudit):
    """
    局部历史引用须另行核对前序轮次。
    """

    # 原问是否指向被选中的历史轮次和维度。
    reference: CheckDecision


class MemberAudit(PlanAudit):
    """
    同列成员的取值范围与结果分组分别核实，集合不能证明是否应当分组。
    """

    # 分组列、合计或逐组返回的要求，以及排序和截断是否一致。
    grouping: CheckDecision


class ContextRevisionReference(RevisionReference):
    """
    问数上下文、规划及复核节点按固定生成模型修订回查。
    """

    # 仅接受问数生成模型支持的协议。
    protocol: Literal["OPENAI_CHAT_COMPLETIONS", "ANTHROPIC_MESSAGES"]


class RerankRevisionReference(RevisionReference):
    """
    重排回执核对原修订，不需要凭据。
    """

    # 回查只接受实际重排协议。
    protocol: RerankProtocol


class RerankConfiguration(ModelConfiguration):
    """
    首次调用使用已固定且仍允许外发的重排配置。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 其他模型能力不进入重排服务。
    protocol: RerankProtocol


class RerankJob(BaseModel):
    """
    只处理 Java 已按真实授权、版本和摘要核验的片段正文。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 原调用使用冻结配置，回读使用无凭据的同修订引用。
    model: RerankConfiguration | RerankRevisionReference = Field(repr=False)
    # 与实际向量召回一致的本轮检索表述。
    query: str = Field(min_length=1, max_length=2600, repr=False)
    # 重排必须接收和返回同一批候选，不能在请求模型之前丢弃低位命中。
    documents: list[Annotated[str, Field(min_length=1, max_length=8500)]] = Field(
        min_length=2, max_length=MAX_RECALL_HITS, repr=False
    )


class RerankOrder(BaseModel):
    """
    排序只返回原始索引，无权创建或删除候选。
    """

    # 零起始编号的完整排列。
    order: list[Annotated[int, Field(ge=0, lt=MAX_RECALL_HITS)]] = Field(
        min_length=2, max_length=MAX_RECALL_HITS
    )


class RequestedTerm(BaseModel):
    """
    用户明确指定的筛选片段及肯定或否定方向。
    """

    model_config = ConfigDict(extra="forbid")
    # 原样复制包含或排除的完整表达。
    phrase: str = Field(min_length=1, max_length=1210)
    # 完整片段中的业务值，不改写成业务编码。
    value: str | None = Field(default=None, min_length=1, max_length=120)
    # 原样复制用户提到的字段或维度，未提到时留空。
    field: str | None = Field(default=None, min_length=1, max_length=80)
    # 明确包含或排除。
    mode: Literal["INCLUDE", "EXCLUDE"] | None = None
    # 语义复核收到 Java 标记的实际来源。
    source: Literal["QUESTION", "SUPPLEMENT"] | None = None
    # 补充仅操作用户筛选，原问没有补充动作。
    action: Literal["APPEND", "REPLACE", "REMOVE"] | None = None
    # 从补充原文开头到当次值或字段末尾的前缀，用于验证实际位置。
    through: str | None = Field(default=None, min_length=1, max_length=1210)
    # 独立提取的同一名称短边界，不能由物理计划赋值。
    boundary: SkipJsonSchema[str | None] = Field(default=None, min_length=1, max_length=120)
    # 仅由本地流程按实际追问绑定，外部模型无权指定。
    replyDimension: SkipJsonSchema[str | None] = Field(default=None, max_length=80)  # noqa: N815

    @model_serializer(mode="wrap")
    def keep_legacy_location_shape(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        原问和旧回执未提供定位时，保留原响应与模型输入形状。
        """
        data = handler(self)
        if self.boundary is None:
            data.pop("boundary", None)
        if self.replyDimension is None:
            data.pop("replyDimension", None)
        if self.through is None:
            # 仅新补充有有效定位时才写入该字段。
            data.pop("through", None)
        return data


class Ranking(BaseModel):
    """
    业务聚合值的排序要求，独立于物理分组列和检索候选的相关性次序。
    """

    model_config = ConfigDict(str_strip_whitespace=True, extra="forbid")
    # NONE 明确表示没有按聚合值排序的要求。旧回执缺少整个对象。
    order: Literal["ASC", "DESC", "NONE"] | None = None
    # 只排序而不截取时为空。越界数交由理解节点追问，不改为默认行数。
    limit: StrictInt | None = None

    @model_serializer(mode="wrap")
    def omit_missing_parts(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        与 Java 回读对齐，没有组数限制时不写空键。
        """
        return {key: value for key, value in handler(self).items() if value is not None}


class Requirement(BaseModel):
    """
    核验过原话位置的运算边界，不能由规划补造。
    """

    model_config = ConfigDict(extra="forbid")
    # 用户要求的计算方式。
    kind: Literal[
        "MEASURE",
        "COUNT_KEYS",
        "COUNT_ROWS",
        "SUM_ONCE",
        "WEIGHTED",
        "SHARE",
        "SEQUENCE",
        "UNKNOWN",
    ]
    # 支撑计算要求的原话片段。
    expression: str = Field(max_length=120)
    # 占比分子采用的条件关系。
    numerator: Literal["EQUAL", "EXCLUDE", "UNION", "UNKNOWN"]
    # 用户明确指定的分母范围。
    denominator: str = Field(max_length=120)
    # 原话要求的交付单位。
    unit: str = Field(max_length=32)


class AnswerIntent(BaseModel):
    """
    意图阶段冻结数据、定义或混合答复，运算要求独立于物理绑定。
    """

    model_config = ConfigDict(extra="forbid")
    # 区分数据、知识和混合答复。
    mode: Literal["DATA", "KNOWLEDGE", "MIXED"]
    # 本次答复需要完成的计算要求。
    calculations: list[
        Literal["TENTHS", "PERCENT", "DIVISION", "AVERAGE", "PRODUCT", "PARALLEL"]
    ] = Field(max_length=6)
    # 只追加到已完成原话核对的意图，历史输入不新增空字段。
    requirement: Requirement | None = None

    @model_serializer(mode="wrap")
    def omit_unverified(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        沿用原回执形状。
        """
        data = handler(self)
        if self.requirement is None:
            data.pop("requirement", None)
        return data


class ChapterChoice(BaseModel):
    """
    知识选择只接受本轮候选序号，不允许生成 SQL 或自行撰写答案。
    """

    model_config = ConfigDict(extra="forbid")
    # 获准引用的候选章节序号，缺少依据时留空。
    index: StrictInt | None = Field(ge=0)


class TurnLink(BaseModel):
    """
    历史引用落在已授权的实际轮次。模型不能直接生成请求标识。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 由本次冻结的记忆定位，不能从其他会话查询。
    requestId: str = Field(min_length=1, max_length=36)  # noqa: N815
    # 仅更换日期时复用整体计划，其余情形独立规划。
    repeat: bool
    # 日期由日历、原执行窗口或相邻日确定。
    period: Literal["QUESTION", "SAME", "NEXT", "PREVIOUS", "NEXT_MONTH", "PREVIOUS_MONTH"]
    # 省略年份的月份只从被引用的单一年份补齐。
    month: int | None = Field(default=None, ge=1, le=12)
    # 只继承展示维度，不携带旧度量。
    grouping: bool
    # 仅引用一项明确的历史等值筛选。
    scope: str | None = Field(default=None, min_length=1, max_length=80)


class QueryGoal(BaseModel):
    """
    用户要求的统计目标。只能引用用户原话，不包含模型猜测的物理字段或 SQL。
    """

    model_config = ConfigDict(str_strip_whitespace=True, extra="forbid")
    # 新协议在理解阶段确定，后续节点不得改写。
    answer: AnswerIntent | None = None
    # 完整度量短语。名称不明确时可以只填写其他有证据的属性。
    measure: str | None = Field(default=None, min_length=1, max_length=120)
    # 分组维度属于结果粒度，不能充当等值参数。
    dimension: str | None = Field(default=None, min_length=1, max_length=80)
    # 改变度量含义的限定，例如损耗扣除前后，不是筛选组织或日期。
    qualifier: str | None = Field(default=None, min_length=1, max_length=120)
    # 仅分子成立的状态或子集原文，不是分母的公共条件。
    subset: str | None = Field(default=None, min_length=1, max_length=600)
    # 占比的共同总体原文，与分子专属条件分开核验。
    population: str | None = Field(default=None, min_length=1, max_length=600)
    # 用户明确要展开的时间轴，不参与业务分组的排序或截取。
    axis: str | None = Field(default=None, min_length=1, max_length=120)
    # 明确覆盖全体的原词，与逐个指定成员及单值回指互斥。
    whole: str | None = Field(default=None, min_length=1, max_length=120)
    # 由理解节点按原文边界确认的独立回指前缀，模型不能填写。
    referenceClause: str | None = Field(default=None, min_length=1, max_length=120)  # noqa: N815
    # 由理解流程核实原句和候选序号后生成。
    link: SkipJsonSchema[TurnLink | None] = None
    # 本轮只编辑历史筛选，保留其余已核实计划，旧回执没有此标志。
    filterOnly: bool | None = None  # noqa: N815
    # 明确加权平均时才提供权重名词，物理分母须从同版发布核实。
    weight: str | None = Field(default=None, min_length=1, max_length=80)
    # 与分组原词共同确定业务排行，旧检查点不增加空对象。
    ranking: Ranking | None = None
    # 用户限定的输入名单规模，不能用作结果行上限。
    memberCount: StrictInt | None = Field(default=None, ge=1)  # noqa: N815

    @model_serializer(mode="wrap")
    def omit_missing_parts(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        原问中没有的目标成分不参与后续调用和回执指纹。
        """
        return {k: v for k, v in handler(self).items() if v is not None}


class MetricChoice(BaseModel):
    """
    有口径限定时，规划先从本轮已授权指标中选出有完整依据的一项。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 从零开始的候选位置，无匹配依据时留空，不允许模型自行写入表达式。
    index: StrictInt | None = Field(ge=0)
    # 同时存在多种有效解释且用户无法区分时，先向用户确认。
    ambiguous: bool = False


class SubjectChoice(BaseModel):
    """
    仅选择点名对象对应的同版确认列，不生成值、操作符或整份查询计划。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 零起始的候选序号，无法核实对象的字段时显式返回 null。
    index: StrictInt | None = Field(ge=0)


class Reset(BaseModel):
    """取消一项历史设置必须附带本轮的明确依据。"""

    model_config = ConfigDict(extra="forbid", strict=True)
    target: Literal["GROUP", "ORDER", "LIMIT", "USER_FILTERS"]
    phrase: str = Field(min_length=1, max_length=120)


# 受理过的正式公式携带完整列序，模型没有修改公式或选择其物理操作数的权限。
FORMAL_ARITY = {
    "SUM": 1,
    "COUNT_DISTINCT": 1,
    "SUM_DIFFERENCE": 2,
    "SUM_PRODUCT": 2,
    "SUM_PER_DISTINCT": 2,
    "SUM_RATIO": 2,
    "COUNT_SHARE": 2,
}
FORMAL_OPS = (*FORMAL_ARITY, "EXPRESSION")


class Changes(BaseModel):
    """
    仅表达本轮时间、展示和取值用途，沿用已有条件、目标和历史身份。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 本次日期依据。没有日期必须保留未指定状态。
    period: Literal["GIVEN", "SAME", "NEXT", "PREVIOUS", "UNSET"]
    # 时间轴不与起止日期绑定。
    grain: Literal["DAY", "TOTAL", "KEEP"]
    # 原问里表达期间或相邻日期的依据。
    span: str | None = Field(default=None, max_length=120)
    # 明确的日期边界交由程序复核。
    start: str | None = Field(default=None, max_length=10)
    # 结束日与起始日均包含在期间内。
    end: str | None = Field(default=None, max_length=10)
    # 只保留明确的计量单位请求。
    unit: str | None = Field(default=None, max_length=32)
    # 区别原值披露与统计计算。
    output: Literal[
        "VALUE",
        "RAW",
        "FIELD_SUM",
        "FIELD_AVG",
        "FIELD_MIN",
        "FIELD_MAX",
        "FIELD_COUNT",
        "FIELD_COUNT_DISTINCT",
        "DIVIDE",
        "SUBTRACT",
        "ANALYSIS",
        "STATE_END",
        "STATE_AVG",
    ]
    # 仅高级计算要求可使用受限运算图。
    program: Program | None = None
    # 只清除明确指定的历史属性。旧任务不带此键。
    resets: list[Reset] | None = Field(default=None, min_length=1, max_length=4)
    # 第二个指标的原词，顺序决定分母或减数。
    operand: str | None = Field(default=None, min_length=1, max_length=120)

    @model_serializer(mode="wrap")
    def unchanged(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        不改变第五版已受理轮次的回放结构。
        """
        result = handler(self)
        if self.program is None:
            result.pop("program", None)
        if self.resets is None:
            result.pop("resets", None)
        return result


class Intent(BaseModel):
    """
    检索表述和独立于任何发布定义的明确用户筛选。
    """

    model_config = ConfigDict(str_strip_whitespace=True, extra="forbid")
    # 本轮结构化修改仅在新工作流中由受控理解阶段填写。
    changes: SkipJsonSchema[Changes | None] = None
    # 去掉无关口语后的业务检索表述。
    retrievalQuery: str = Field(min_length=1, max_length=600)  # noqa: N815
    # 与检索改写分离，供规划核对用户想要的输出。
    goal: QueryGoal | None = None
    # 旧版本回执只有检索表述，当前模型输出必须包含条件数组。
    conditions: list[RequestedTerm] | None = Field(default=None, max_length=16)
    # 只由本地流程生成缺项提示，不能接受模型自行构造的提示。
    prompt: SkipJsonSchema[str | None] = Field(default=None, max_length=180)
    # 无法确定包含、排除、组合或补充覆盖范围时置为真。
    ambiguous: bool | None = None
    # 区分没有选定指标与明确维度内的范围歧义。
    ambiguity: Literal["METRIC", "SCOPE", "RANKING", "MEMBERS"] | None = None
    # 原问题明确要求沿用的单个业务维度，逐字引用用户原话。
    scopeReference: str | None = Field(default=None, min_length=1, max_length=80)  # noqa: N815
    # 只有补充节点确认当前缺项已明确时给出判断。
    resolvesClarification: bool | None = None  # noqa: N815

    @model_serializer(mode="wrap")
    def keep_legacy_intent_shape(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        普通回执及历史回读保留原字段形状。
        """
        data = handler(self)
        if self.changes is None:
            # 旧指纹不能包含新属性。
            data.pop("changes", None)
        if self.prompt is None:
            data.pop("prompt", None)
        if self.goal is None:
            # 历史回执不增加空目标。
            data.pop("goal", None)
        if self.ambiguity is None:
            data.pop("ambiguity", None)
        if self.scopeReference is None:
            # 只在实际存在单维度回指时增加字段。
            data.pop("scopeReference", None)
        if self.resolvesClarification is None:
            # 旧回执保持原形状。
            data.pop("resolvesClarification", None)
        return data


class ClarificationContext(BaseModel):
    """
    同一次问数此前的明确目标与已核验答复。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 前一轮已核实的查询目标。
    goal: QueryGoal | None = None
    # 用户此前提供的澄清答复。
    answers: list[str] = Field(repr=False)
    # 只供内部增量合并，模型不可改写前序确认结果。
    snapshot: Intent | None = Field(default=None, repr=False)

    @model_serializer(mode="wrap")
    def keep_legacy_shape(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        不改变历史回执指纹。
        """
        data = handler(self)
        if self.snapshot is None:
            data.pop("snapshot", None)
        return data


class ContextJob(BaseModel):
    """
    检索前的上下文节点接收原话、获准记忆和必要的澄清问题。
    """

    model_config = ConfigDict(hide_input_in_errors=True, extra="forbid")
    # 首次调用含有凭据，回读只校验同一修订的身份。
    model: ChatConfiguration | ContextRevisionReference = Field(repr=False)
    # 用户本轮原话及补充内容。
    question: str = Field(min_length=1, max_length=1210, repr=False)
    # Java 核验过的同源历史和原业务时间锚点。
    memory: dict | None = Field(default=None, repr=False)
    # 版本冻结后不因恢复而自动升级。
    workflowVersion: Literal[2, 3, 4, 5, 6, 7] | None = None  # noqa: N815
    # 新请求的补充理解不丢失此前已经给出的目标。
    prior: ClarificationContext | None = Field(default=None, repr=False)
    # 用户实际看到的澄清问题，帮助识别只有一个值的答复。
    clarification: str | None = Field(default=None, max_length=180, repr=False)
    # 本轮澄清对应的原问，提供给补充理解检查是否仍有未解决的歧义。
    originalQuestion: str | None = Field(default=None, max_length=600, repr=False)  # noqa: N815
    # 名单待补数量由原始意图扣除已有成员得到，最后一次可以只缺一个。
    memberCount: int | None = Field(default=None, ge=1)  # noqa: N815

    @property
    def structured_answer(self) -> bool:
        """
        第二版起冻结答复目标，后续协议不降低已有意图核验。
        """
        return self.workflowVersion in (2, 3, 4, 5, 6, 7)

    @property
    def scoped_workflow(self) -> bool:
        """
        第四版只增加发布身份依据，继续沿用第三版意图和范围核验。
        """
        return self.workflowVersion in (3, 4, 5, 6, 7)

    @model_serializer(mode="wrap")
    def keep_legacy_context_shape(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        省略未使用的澄清问题，保持既有节点的回执指纹。
        """
        data = handler(self)
        for key in ("clarification", "originalQuestion", "memberCount", "prior", "workflowVersion"):
            # 新旧可选字段都不改变既有节点的回读指纹。
            if data.get(key) is None:
                data.pop(key, None)
        return data


class ShareOperand(BaseModel):
    """
    按原文顺序区分发生背景、状态谓语和计量对象，只有单一肯定状态可以绑定等值公式。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 状态发生前的时间、背景及前置事件。
    before: str = Field(max_length=600)
    # 紧接背景、只说明最终业务状态的原词。
    state: str = Field(min_length=1, max_length=120)
    # 剩下的计量对象和单位等原文。
    after: str = Field(max_length=600)
    # 排除、并列或其他关系不能降级为一个正向等式。
    relation: Literal["EQUAL", "EXCLUDE", "COMPOUND", "UNKNOWN"]


def normalize_provider_goal(value: object) -> object:
    """
    仅转换模型将基础聚合放进附加运算列表的单一表示。
    真实公式仍由授权指标决定。混合运算、未知值及跨端回执继续严格校验。
    """
    if isinstance(value, dict) and isinstance(answer := value.get("answer"), dict):
        # 普通汇总不构成额外的复合运算，不向后续节点下发模型指定的 SQL 算子。
        if answer.get("calculations") == ["SUM"]:
            return {**value, "answer": {**answer, "calculations": []}}
    return value


# 模型适配只在理解原问及补答时生效，正式 Intent 和 Plan 不放宽枚举。
ProviderGoal = Annotated[QueryGoal, BeforeValidator(normalize_provider_goal)]


class QuestionIntent(Intent):
    """
    首次理解必须说明对象集合如何确定。判断只用于核实筛选完备性，历史回执不增加键。
    """

    # 对提供方返回的目标先做结构归一，再进入严格的内部协议。
    goal: ProviderGoal | None = None
    # 新问题可回指已授权历史，但无权对另一轮澄清作答。该标记仅由补充节点返回。
    resolvesClarification: SkipJsonSchema[bool | None] = Field(default=None, exclude=True)  # noqa: N815
    # 单次原问最多提供八项条件，补答由后续节点累计。
    conditions: list[RequestedTerm] | None = Field(default=None, max_length=8)
    # 多句任务分别记录是否要求交付数值或定义，仅在理解阶段汇总。
    outputs: list[Literal["DATA", "KNOWLEDGE", "MIXED", "CONTEXT"]] | None = Field(
        default=None, exclude=True
    )
    # 按条件计算出的集合、逐一给定的对象、仍缺少身份的对象集合。
    objectScope: Literal["QUERY", "MEMBERS", "UNRESOLVED"] = Field(exclude=True)  # noqa: N815
    # 尚未落实为实际成员的指代原词，用于核对占位范围，不作为业务值传给规划。
    memberReference: str | None = Field(default=None, exclude=True, max_length=120)  # noqa: N815
    # 独立的分子定位结果只用于理解阶段的原文校验，后续沿用统一目标。
    numerator: ShareOperand | None = Field(default=None, exclude=True)

    @field_validator("resolvesClarification")
    @classmethod
    def no_prior_answer(cls, value: bool | None) -> None:
        """
        首问没有对应的待答槽位，提供方返回的布尔值不能改变追问状态。
        """
        return None


class ScopeEdit(BaseModel):
    """
    模型只选择短片段及操作，原话位置由服务端核对。
    """

    model_config = ConfigDict(extra="forbid")
    # 当前操作值或撤销字段所处的片段编号。
    segment: int = Field(ge=1)
    # 紧凑片段内相同词的出现次数，从 1 开始，唯一出现时可省略。
    occurrence: int | None = Field(default=None, ge=1)
    # 追加、整列替换或撤销。
    action: Literal["APPEND", "REPLACE", "REMOVE"]
    # 原话值和方向。整列撤销只填实际字段词。
    value: str | None = Field(default=None, min_length=1, max_length=120)
    # 本次编辑的取值应包含还是排除。
    mode: Literal["INCLUDE", "EXCLUDE"] | None = None
    # 用户实际说出的字段词，未提及时空缺。
    field: str | None = Field(default=None, min_length=1, max_length=80)


class ReferenceScopeReview(BaseModel):
    """
    判断回指或分组之外是否仍有影响业务范围的歧义。
    """

    model_config = ConfigDict(extra="forbid")
    # 仅判断其他筛选，回指对象由服务端核实并按需询问。
    ambiguous: bool
    # 只有确认无值字段是分组指令时才引用其原文，不能提出新筛选或生成列名。
    dimension: str | None = Field(default=None, min_length=1, max_length=80)


class MemberList(BaseModel):
    """
    补齐名单只提取原始成员，无权修改问数目标、给成员分配字段或生成 SQL。
    """

    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    # 用户明确提及的同一业务属性，仅作已发布字段绑定的依据。
    field: str | None = Field(default=None, min_length=1, max_length=80)
    # 仅列出本条答复中的名称或编号，部分名单可继续补足。
    values: list[Annotated[str, Field(min_length=1, max_length=120)]] = Field(max_length=8)


class SupplementIntent(BaseModel):
    """
    补充节点的模型返回形状，不含重复的原句和前缀。
    """

    model_config = ConfigDict(extra="forbid")
    # 只引用补充原文和合规历史的检索表达。
    retrievalQuery: str = Field(min_length=1, max_length=600)  # noqa: N815
    # 每次编辑各占一条。
    edits: list[ScopeEdit] = Field(max_length=8)
    # 补充明确修订或补齐排行时才返回完整目标，单改筛选继续沿用原要求。
    goal: ProviderGoal | None = None
    # 只有业务含义存在歧义时为真。
    ambiguous: bool
    # 在实际澄清上下文中确认补充是否明确消解了原问题的缺项。
    resolvesClarification: bool | None = None  # noqa: N815


class HistorySummary(BaseModel):
    """
    可追溯的摘要引用，Java 只接受本轮旧计划中真实存在的编号。
    """

    model_config = ConfigDict(extra="forbid")
    # 模型只选择来源，不能输出替换后的口径、结果或权限信息。
    requestIds: list[Annotated[str, Field(pattern=r"^[0-9a-f-]{36}$")]] = Field(  # noqa: N815
        min_length=1, max_length=5
    )


class RelationEvidence(BaseModel):
    """
    关联编译实际核对的已确认修订和键。
    """

    # 关系所属发布的确认修订和全部等值键对。
    revision: Identity
    # 组成已确认关联的有向字段对。
    keys: list[list[Column]]
    # 正式关系和适用期的确认正文。
    rule: str
    # 关联适用条件的正式说明。
    usage: str
    # 本轮实际判定该关系是否适用。
    applicable: bool
    # 人工确认的含首末日窗口，用于核对实际排除原因。
    validFrom: str | None = None  # noqa: N815
    # 适用窗口末日，包含当天。
    validThrough: str | None = None  # noqa: N815


class JoinAssessment(BaseModel):
    """
    关联失败时供独立复核重新判断适用性与连接范围。
    """

    # 实际无法编译的原因和需要接入的表。
    reason: str
    # 计划实际需要接入的表。
    requiredTables: list[str]  # noqa: N815
    # 参与适用期判断的日期列和实际区间。
    dateField: Column | None = None  # noqa: N815
    # 用于核实关联适用期的实际日期边界。
    dateBounds: list[str]  # noqa: N815
    # 此次选路中实际考察的已确认关联。
    relations: list[RelationEvidence]


class PredicateUse(BaseModel):
    """实际参数及其条件来源，不复制受控取值。"""

    model_config = ConfigDict(extra="forbid", strict=True)
    # 绑定列、比较运算、原条件下标及参数序号。
    field: Column
    operator: Literal["IN", "EQ", "NE"]
    source: int = Field(ge=0)
    position: int = Field(ge=1)


class CompiledShape(BaseModel):
    """单分支编译器实际采用的轴、排序和绑定。"""

    model_config = ConfigDict(extra="forbid", strict=True)
    predicates: list[PredicateUse]
    axis: Column | None = None
    dimension: Column | None = None
    direction: Literal["ASC", "DESC"] | None = None
    maximum: int | None = Field(default=None, ge=1)


class CandidateEvidence(BaseModel):
    """
    候选的正式片段、物理列及实际编译的范围。
    """

    # 旧工作流及未完成编译的候选没有该回执。
    actual: CompiledShape | None = None
    # 已获准的正文和指标规则。
    snippet: dict
    # 能用来比较两个候选的物理列和当前修订。
    columns: list[dict]
    # 确实编译后的查询范围，未编译时留空。
    observedPlan: Plan | None = None  # noqa: N815
    # 实际读取的物理对象编号和绑定日期。
    actualObjects: list[Identity]  # noqa: N815
    # 编译候选实际绑定的日期参数。
    boundDates: list[str]  # noqa: N815
    # 实际 SQL 使用的等值关联键对。
    joinKeys: list[list[Column]] | None = None  # noqa: N815
    # 连接阶段落选的已确认关联和适用依据。
    joinAssessment: JoinAssessment | None = None  # noqa: N815


class ConditionComparison(BaseModel):
    """
    固定值与用户条件在实际源列规则下的比较事实。
    """

    # 与候选固定值核对的用户条件。
    requested: Condition
    # 两个绑定值在源列比较规则下是否相同。
    equal: bool


class CandidateExclusion(BaseModel):
    """
    Java 在本轮核对的候选身份和有限排除理由。
    """

    # 实际核验的发布绑定和正文片段位置。
    binding: Identity
    # 被排除片段在当前版本中的序号。
    ordinal: int
    # 服务端生成的排除原因。
    reason: str
    # 与用户范围冲突的正式固定条件。
    fixedFilters: list[Condition] = Field(default_factory=list, max_length=8)  # noqa: N815
    # 此候选参与比较时的正式依据。
    evidence: CandidateEvidence | None = None
    # 固定值冲突时的类型化比较事实。
    comparison: ConditionComparison | None = None


class SelectionReview(BaseModel):
    """
    供独立语义复核覆盖用户原话、绑定条件和未采用的候选。
    """

    # 提取的真实原话片段及其方向。
    terms: list[RequestedTerm] = Field(max_length=16)
    # 已绑定的正式用户范围。
    conditions: list[Condition] = Field(max_length=8)
    # 候选不能执行时的实际原因。
    excluded: list[CandidateExclusion] = Field(max_length=16)
    # 与落选候选同样的物理及实际范围证据。
    selected: CandidateEvidence | None = None


class ModelJob(BaseModel):
    """
    外发内容仅来自 Java 获准范围，不加入 SQL 实际结果。
    """

    model_config = ConfigDict(hide_input_in_errors=True)
    # 回读与首发使用相同的模型身份，只有首发提供凭据。
    model: ChatConfiguration | ContextRevisionReference = Field(repr=False)
    # 本轮送审的原始问题。
    question: str = Field(min_length=1, max_length=1210, repr=False)
    # 本次允许模型读取的治理与知识依据。
    evidence: list[dict] = Field(default_factory=list, max_length=MAX_PLAN_EVIDENCE, repr=False)
    # 本轮生效的输出限制。
    rules: list[str] = Field(default_factory=list, max_length=32, repr=False)
    # 独立于实际计划的冻结语义。
    changes: Changes | None = None
    # 当前等待核验或修正的查询计划。
    plan: Plan | None = Field(default=None, repr=False)
    # 经裁剪和授权核对的会话上下文。
    memory: dict | None = Field(default=None, repr=False)
    # 问题理解节点先于召回提取的原话条件。
    requestedTerms: list[RequestedTerm] | None = Field(default=None, max_length=16, repr=False)  # noqa: N815
    # 当前问题理解节点提取的目标，不得代替已发布指标。
    goal: QueryGoal | None = Field(default=None, repr=False)
    # 补充理解已消解当前歧义。
    resolvedClarification: bool | None = None  # noqa: N815
    # 仅语义复核读取服务端核对过的选路。
    selection: SelectionReview | None = Field(default=None, repr=False)

    @field_validator("evidence")
    @classmethod
    def validate_semantics(cls, evidence: list[dict]) -> list[dict]:
        """
        在写入节点指纹前核验新目录，旧回执仍使用原始键集合。
        """
        for snippet in evidence:
            if "publishedMetricNames" in snippet:
                # 名称索引仅由固定发布身份提供，异常输入不能变成静默的无约束候选。
                names = snippet["publishedMetricNames"]
                if not isinstance(names, list) or any(
                    not isinstance(name, str) or not name.strip() for name in names
                ):
                    raise ValueError("INVALID_PUBLISHED_METRIC_NAMES")
            if "semantic" in snippet:
                # 保留原始形状，不为旧调用追加缺省字段。
                SemanticCatalog.model_validate(snippet["semantic"])
        return evidence

    @model_serializer(mode="wrap")
    def keep_legacy_receipt_shape(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        省略旧节点输入中不存在的新空字段，以原有指纹恢复已登记请求。
        """
        data = handler(self)
        for name in ("requestedTerms", "selection", "goal", "resolvedClarification", "changes"):
            # 明确的空条件列表属于新请求，仍保留。
            if data.get(name) is None:
                data.pop(name, None)
        if data.get("plan") is not None:
            # 旧条件只有字段和值，新排除标识在确有排除时才入指纹。
            for condition in data["plan"].get("filters", ()):
                if condition.get("exclude") is None:
                    condition.pop("exclude", None)
        selection = data.get("selection")
        if selection is not None:
            # 已冻结的旧复核输入只包含原范围和有限排除理由。
            if selection.get("selected") is None:
                selection.pop("selected", None)
            for reason in selection["excluded"]:
                if reason.get("evidence") is None:
                    reason.pop("evidence", None)
                if reason.get("comparison") is None:
                    reason.pop("comparison", None)
            candidates = [selection.get("selected")] + [
                reason.get("evidence") for reason in selection["excluded"]
            ]
            for evidence in candidates:
                # 保持已登记复核输入的原有字段形状。
                if evidence is not None:
                    for name in ("joinKeys", "joinAssessment", "actual"):
                        if evidence.get(name) is None:
                            evidence.pop(name, None)
                    for relation in (evidence.get("joinAssessment") or {}).get("relations", []):
                        # 已登记的旧复核输入没有结构化边界。
                        for name in ("validFrom", "validThrough"):
                            if relation.get(name) is None:
                                relation.pop(name, None)
        for term in (data.get("requestedTerms") or []) + (selection or {}).get("terms", []):
            # 已登记旧条件没有这些定位字段，空值不进入回执指纹。
            for name in ("source", "action"):
                if term.get(name) is None:
                    term.pop(name, None)
        return data


class ExplanationJob(BaseModel):
    """
    解释服务只能收到 Java 授权的有限结果快照。
    """

    model_config = ConfigDict(hide_input_in_errors=True, extra="forbid")
    # 当前解释节点绑定的模型配置。
    model: ChatConfiguration = Field(repr=False)
    # 当前查询实际快照中可披露的统计范围。
    scope: str | None = Field(default=None, repr=False)
    # 结果按可信顺序列出，供模型引用的编号从 1 开始。
    facts: list[str] = Field(min_length=1, max_length=20, repr=False)


class ExplanationSelection(BaseModel):
    """
    说明模型只能选择授权结果中的事实。
    """

    model_config = ConfigDict(extra="forbid")
    # 至多引用三条事实，正文由 Java 组装。
    factIds: list[StrictInt] = Field(min_length=1, max_length=3)  # noqa: N815
