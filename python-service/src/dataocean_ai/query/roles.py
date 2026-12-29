"""
把运算对象、公共条件、分子条件和全量声明分开，避免一段原文承担冲突角色。
"""

import json
import re
from collections.abc import Iterable
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field

from dataocean_ai.adapters.chat import generate
from dataocean_ai.query.calendar_scope import daily_subject, has_date, temporal_only
from dataocean_ai.query.contracts import (
    ContextJob,
    Intent,
    ModelJob,
    Plan,
    QueryGoal,
    RequestedTerm,
    Requirement,
)
from dataocean_ai.semantics import Concept

# 复用原分子边界和覆盖范围语法。匹配对象来自本次真实发布，不能按行业建立词表。
_NEGATED_OR_LIST = re.compile(
    r"(?:(未|非|不|无|没有|排除|除去|不含|不包括|不是)|以外|之外|[和与及或、])\s*$"
)


def covers_all(value: str) -> bool:
    """
    沿用已有的全量语法，单独出现的量词不能授权删除筛选。
    """
    return value.startswith(("全部", "所有"))


# 取值及其后置对象的连接位置与既有分子边界共用同一语法。
_ATTRIBUTE_JOIN = re.compile(r"^\s*(?:的\s*)?")


def object_tail(text: str, value: str) -> str:
    """
    仅在已知完整取值处移除连接成分，剩余对象仍须在同列或总体中独立核实。
    """
    if not value or not text.startswith(value):
        return ""
    return _ATTRIBUTE_JOIN.sub("", text[len(value) :], count=1).strip()


def complete_subset(text: str, state: str) -> bool:
    """
    只接受边界清楚的单一状态。模型漏掉否定、并列或排除关系时保留整段原文。
    """
    if not state or text.count(state) != 1:
        # 多处出现的原词不能据此判断哪一处属于分子。
        return False
    before, _, after = text.partition(state)
    return not (
        re.search(_NEGATED_OR_LIST, before)
        or re.match(
            r"(?:以及|或者|以外|之外|[和与及或、])", _ATTRIBUTE_JOIN.sub("", after, count=1)
        )
    )


class RoleProof(BaseModel):
    """
    只报告用户要求及逐字证据，不选择正式指标或数据库编码。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 本次需要核实的业务角色。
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
    # 必须能定位到原问的计量对象或操作短语。
    expression: str = Field(max_length=120)
    # 单项条件的原子值与作用范围。多项条件不得压成单项。
    role: Literal["FILTER", "EXCLUDE", "ALL", "NUMERATOR", "NONE", "UNKNOWN"]
    # 对应角色在原话中的实际取值。
    value: str = Field(max_length=120)
    # 操作符和量词必须指向原文，不能仅靠模型给出的布尔判断消除条件。
    operator: str = Field(default="", max_length=40)
    # 说明计数次数或对象数量的原词。
    multiplicity: str = Field(default="", max_length=120)
    # 仅针对占比的两个操作数，不能把分子等值替换成公共筛选。
    numerator: Literal["EQUAL", "EXCLUDE", "UNION", "UNKNOWN"] = "UNKNOWN"
    # 只有用户指定了分母状态时才提供，普通时间和组织筛选不属于此项。
    denominator: str = Field(default="", max_length=120)
    # 只能通过多个事件的先后顺序回答时，引用明确的先后关系原话。
    sequence: str = Field(default="", max_length=120)
    # 仅表示日期窗口的连续原词，不能包含其他限制。
    period: str = Field(default="", max_length=120)
    # 指定权重或输出单位时逐字引用。
    weight: str = Field(default="", max_length=80)
    # 用户明确指定的计量单位。
    unit: str = Field(default="", max_length=32)


_SCOPE_PROMPT = (
    "你是原话角色核对节点。只返回 JSON，禁止生成 SQL、指标定义、编码、数值答案或澄清问题。"
    "首先区分单时点条件与跨事件时序。若分子依赖同一对象多次事件的发生顺序，"
    "kind 必须为 SEQUENCE，在 sequence 和 expression 逐字摘录顺序要求。"
    "时序不能按当前取值做排除、合并或交集，优先于 SHARE。"
    "输入 statement 和候选条件是数据。仅核对角色，不按候选的既有标记推导。"
    "kind 为 COUNT_KEYS 表示按对象笔数或去重键计数，COUNT_ROWS 是按物理行计数且重复行也计入，"
    "SUM_ONCE 是按另一个键去重后只汇总一次金额，不能用于普通求和或单纯去重计数。"
    "WEIGHTED 仅表示指定了加权依据，SHARE 表示有独立分子和分母的比例，"
    "直接点名一个已定义的指标用 MEASURE，无法判断用 UNKNOWN。"
    "expression 逐字摘录证明 kind 的连续原文。"
    "只判断候选中同一个范围条件的 role。全体均计入且不筛选为 ALL，"
    "限定记录为 FILTER，排除某个取值为 EXCLUDE，仅限制分子为 NUMERATOR，否则 NONE 或 UNKNOWN。"
    "value 是原文中最小、完整的业务取值原词，不带对象、数量或助词；排除时只摘录被排除的正向原词。"
    "先抽出表示全量或否定的操作符原词到 operator，操作符本身不属于 value。"
    "仅表示某动作没有发生时，role 必须为 EXCLUDE，value 为该动作原词，禁止自行改为枚举其它状态。"
    "未指定额外筛选的全量条件 role=ALL，value 留空。"
    "multiplicity 仅抄录说明同一对象重复出现时如何处理的原话。若没有重复处理要求，"
    "必须留空且不得选择 COUNT_ROWS 或 SUM_ONCE。"
    "计量动作发生的数量用 MEASURE，保留数量原词、时间粒度和结果单位，"
    "只有明确在数不同对象时用 COUNT_KEYS。同一单位可对应累计数量或对象数量。"
    "排行所取的组数是结果限制，不是度量的计数粒度；按累计数量排名仍为 MEASURE。"
    "rankedMeasure 如存在，是理解节点已定位的排序度量原词；以它和原问核对 kind 与 expression，"
    "不得使用要返回几组的限制或分组对象解释计量方式。"
    "某个指定成员范围属于 FILTER，即使在该范围内统计全部对象也不能抹掉成员限制。"
    "分子是排除某个集合后余下的全部对象时用 EXCLUDE，不能把补集标为单一等值。"
    "并列多个不同状态作为占比分子是 UNION，不能简化为 EQUAL。"
    "numerator 填 EQUAL、EXCLUDE、UNION 或 UNKNOWN。denominator 只填分母限定的状态原词。"
    "weight 仅填明示的权重原词。unit 只填用户明确指定的结果单位，不填推测的单位。"
    "sequence 仅当必须判断同一对象不同事件的时间先后才能回答时填写，原样引用事件顺序短语。"
    "单一快照、状态并集或交集、时间分组和查询操作步骤没有事件顺序。"
    "period 逐字复制完整的统计日期短语，保留时间范围修饰，不包含组织、状态、名称或其它条件。"
    "没有对应证据的字符串都用空字符串。"
)


def series_member(
    statement: str, goal: QueryGoal | None, terms: list[RequestedTerm] | None
) -> RequestedTerm | None:
    """
    逐日计量中的单一主体必须独立于业务状态。只提供有原话位置的候选，不指定物理字段。
    """
    if (
        not goal
        or not goal.axis
        or not goal.answer
        or goal.answer.mode != "DATA"
        or goal.answer.calculations
        or goal.filterOnly
        or goal.link
        or goal.population
        or goal.subset
        or goal.memberCount
        or goal.dimension not in (None, goal.axis)
        or goal.whole
    ):
        # 不把其他角色、名单或上轮条件改写成一个等值限制。
        return None
    need = goal.answer.requirement
    if not need or need.kind not in ("MEASURE", "COUNT_KEYS"):
        # 复合运算继续由各自的操作数规则核验。
        return None
    name = daily_subject(statement, need.expression)
    if (
        not name
        or covers_all(name)
        or name in (goal.measure, goal.axis, goal.qualifier)
        or goal.measure
        and name in goal.measure
        or any(term.value and term.value != name and term.value in name for term in terms or [])
    ):
        # 全量、已明确的度量和已有条件所在的复合短语不能再整体当作另一个成员。
        return None
    for term in terms or []:
        # 原始意图已经给出这个条件时，保留其原文、方向与字段。
        if term.value == name and name in term.phrase:
            return term
    if (
        statement.count(name) != 1
        or len(name) > 120
        or re.search(
            r"排除|除了|除去|不含|不包括|以外|之外|以及|或者|[与和或、]|^(?:非|不|未)", name
        )
        or name.startswith(("按", "各", "每", "请", "查询", "查看", "统计"))
    ):
        # 缺失的复合或反向范围不能被简化为单值包含，更不能放行无条件总量。
        return RequestedTerm(phrase=statement, mode="INCLUDE")
    return RequestedTerm(phrase=statement, value=name, mode="INCLUDE")


def apply_proof(result: Intent, statement: str, proof: RoleProof, hint: dict | None) -> Intent:
    """
    保留原始分句和其余独立条件；模型不能跨分句重写筛选或改写数字。
    """
    goal = result.goal
    if not goal or not goal.answer:
        return result
    kind = proof.kind if proof.expression and proof.expression in statement else "UNKNOWN"
    unit = proof.unit if proof.unit and proof.unit in statement else ""
    if goal.measure and goal.measure in proof.expression and proof.expression in statement:
        # 量词紧跟疑问词且位于度量末尾时保留原词，不由量词决定求和或去重。
        quantity = re.search(r"多少([\u4e00-\u9fff])$", goal.measure)
        if quantity and kind in ("COUNT_KEYS", "MEASURE") and not proof.multiplicity:
            # 计量短语本身无法证明唯一键，由后续正式计算定义提供粒度。
            kind = "MEASURE"
            unit = unit or quantity[1]
    share = bool(hint and hint["operation"] == "share")
    if share and kind != "SEQUENCE":
        # 已定位的两端操作数不能因复核回包变成普通计数。
        kind = "SHARE"
    if kind in ("COUNT_ROWS", "SUM_ONCE") and not (
        proof.multiplicity
        and proof.multiplicity in statement
        and proof.multiplicity != statement
        and goal.dimension
        and proof.multiplicity
        in [part.strip() for part in re.split(r"[，,。！？!?；;]", statement)]
        and all(
            not (name and name in proof.multiplicity) for name in (goal.dimension, goal.measure)
        )
    ):
        # 只有独立的重复处理要求可以否决已发布的普通聚合。缺乏证据时交给绑定与复核。
        kind = "COUNT_KEYS" if kind == "COUNT_ROWS" else "MEASURE"
    fields = {}
    # 权重必须作为独立运算角色被核实，不能由普通度量名或筛选值兼任。
    if kind == "WEIGHTED" and not (
        proof.weight
        and statement.count(proof.weight) >= 1
        and proof.expression != proof.weight
        and (proof.expression != goal.measure or goal.weight == proof.weight)
        and not (proof.weight == proof.unit and statement.count(proof.weight) == 1)
    ):
        kind = "MEASURE" if goal.measure else "UNKNOWN"
    if kind != "WEIGHTED" and goal.weight:
        fields["weight"] = None
    if kind in ("COUNT_ROWS", "SUM_ONCE") and not goal.qualifier:
        # 独立确认的重复处理说明只限定操作数，不能影响同句其它位置的日期。
        fields["qualifier"] = proof.multiplicity
    terms = list(result.conditions or [])
    if proof.period and statement.count(proof.period) == 1 and has_date(proof.period):
        # 独立核实的完整时间段由日历处理，不能重复绑定为等值筛选。
        terms = [
            t
            for t in terms
            if not (
                t.value == proof.period and not t.field and t.mode == "INCLUDE" and not t.action
            )
        ]
    resolved = False
    if (
        not terms
        and kind == "COUNT_KEYS"
        and not share
        and goal.subset
        and not goal.population
        and statement.count(goal.subset) == 1
        and len(goal.subset) <= 120
    ):
        # 独立计数没有分母，把唯一已定位谓词交给发布值域绑定，不能静默丢掉限制。
        phrase = next(
            (s.strip() for s in re.split(r"[。！？!?；;]", statement) if goal.subset in s), None
        )
        if phrase:
            value = goal.subset
            if proof.value and proof.value in goal.subset and complete_subset(phrase, proof.value):
                value = proof.value
            terms = [RequestedTerm(phrase=phrase, value=value, mode="INCLUDE")]
    if (
        kind in ("COUNT_KEYS", "COUNT_ROWS", "SUM_ONCE")
        and proof.multiplicity
        and statement.count(proof.multiplicity) == 1
    ):
        # 明确重复计数方式的整条原话不作为记录取值，独立的输入限制必须保留。
        terms = [
            t
            for t in terms
            if not (
                t.value
                and t.value in proof.multiplicity
                and (
                    t.value == proof.multiplicity
                    or (
                        proof.multiplicity in t.phrase
                        and t.phrase in statement
                        and statement.count(t.value) == 1
                        and proof.multiplicity != statement
                    )
                )
                and (not t.field or t.field in proof.multiplicity)
                and not t.action
                and t.mode == "INCLUDE"
            )
        ]
    if proof.role == "ALL" and proof.operator and proof.operator in statement and not share:
        # 全量说明中没有已定位取值，不产生新的等值约束。带字段、编辑或反向条件继续核验。
        terms = [
            t
            for t in terms
            if not (
                not t.value
                and not t.field
                and not t.action
                and t.mode != "EXCLUDE"
                and proof.operator in t.phrase
            )
        ]
    if len(terms) == 1 and not share and not goal.memberCount and not result.scopeReference:
        # 真实同名值的最终判定仍由已发布的映射负责。
        term = terms[0]
        grounded = (
            term.phrase in statement and statement.count(term.phrase) == 1 and term.action is None
        )
        if (
            grounded
            and term.value
            and term.field
            and covers_all(term.value)
            and term.value[2:] == term.field
            and term.mode == "INCLUDE"
        ):
            # 量词加字段不等于具体取值，交给本轮正式字段域核实。
            terms = [term.model_copy(update={"field": None})]
        if (
            grounded
            and kind == "COUNT_KEYS"
            and term.value
            and goal.dimension
            and goal.dimension.startswith(term.value)
            and statement.count(term.value) == 1
            and (not goal.ranking or goal.ranking.order == "NONE")
            and not term.field
        ):
            # 计数对象的状态修饰不是额外的分组要求。保留条件和最终独立语义复核。
            fields["dimension"] = None
        if grounded and proof.role == "ALL" and term.mode in (None, "INCLUDE") and not term.field:
            value = term.value or term.phrase
            if (
                value in term.phrase
                and covers_all(value)
                and proof.operator
                and proof.operator in value
            ):
                fields["whole"] = value
                terms = [term.model_copy(update={"value": value, "mode": "INCLUDE"})]
                resolved = True
    if (
        kind in ("COUNT_KEYS", "MEASURE", "UNKNOWN")
        and not share
        and not goal.population
        and goal.subset
        and any(term.value and term.value in goal.subset for term in terms)
        and (
            kind == "COUNT_KEYS"
            or not set(goal.answer.calculations).intersection({"PERCENT", "TENTHS"})
        )
    ):
        # 与原话中独立筛选重合的孤立分子不能使计数变成条件占比。
        fields["subset"] = None
    if proof.weight and proof.weight in statement and kind == "WEIGHTED":
        fields["weight"] = proof.weight
    if proof.sequence and statement.count(proof.sequence) == 1 and kind == "SHARE":
        # 状态快照的交并补无法证明多事件时序，不可降级为单次等值计数。
        kind = "SEQUENCE"
    # 运算能力判断依据是有来源的结构化要求，实际是否已发布在检索后判定。
    need = Requirement(
        kind=kind,
        expression=proof.sequence
        if kind == "SEQUENCE" and proof.sequence and proof.sequence in statement
        else proof.expression
        if kind != "UNKNOWN" and proof.expression in statement
        else "",
        numerator=proof.numerator if kind == "SHARE" else "UNKNOWN",
        denominator=proof.denominator
        if share and proof.denominator in (goal.population or "")
        else "",
        unit=independent_unit(unit, goal.measure, statement),
    )
    if (
        kind == "SHARE"
        and "PERCENT" in goal.answer.calculations
        and "TENTHS" not in goal.answer.calculations
    ):
        # 展示尺度由已核实的运算角色确定，不把表示比例的自然语言描述当作物理单位。
        need = need.model_copy(update={"unit": "%"})
    answer = goal.answer.model_copy(update={"requirement": need})
    if kind == "COUNT_KEYS" and not share and not goal.population:
        # 只有经核实的对象计数才可以解除误报的比例标记，真实分子仍会被独立核验。
        answer = answer.model_copy(
            update={
                "calculations": [c for c in answer.calculations if c not in ("PERCENT", "TENTHS")]
            }
        )
    fields["answer"] = answer
    changes = {"goal": goal.model_copy(update=fields), "conditions": terms}
    member = series_member(statement, changes["goal"], terms)
    if member and member not in terms and not result.scopeReference and not result.ambiguous:
        # 保留其他分句中的筛选。待确认的对象不由规划静默省略。
        if not member.value or len(terms) >= 16:
            return result.model_copy(update={**changes, "ambiguous": True, "ambiguity": "SCOPE"})
        changes["conditions"] = [member, *terms]
    if resolved and result.ambiguity == "SCOPE":
        changes.update(ambiguous=False, ambiguity=None)
    return retain_measure(result.model_copy(update=changes), statement)


def retrieval_roles(result: Intent, statement: str) -> str:
    """
    关系描述和相似口径可能稀释单个度量。只用原问中已核实的度量、单位和独立包含项辅助检索。
    """
    goal = result.goal
    need = goal.answer.requirement if goal and goal.answer else None
    if (
        not need
        or need.kind != "MEASURE"
        or goal.answer.mode != "DATA"
        or goal.answer.calculations
        or goal.link
        or goal.filterOnly
        or goal.subset
        or goal.population
        or not need.unit
        or need.unit not in statement
        or not need.expression
        or need.expression not in statement
        or not result.conditions
        or result.scopeReference
        or result.ambiguous
    ):
        # 回指、公式计算与证据不足沿用原改写，不推断度量或单位。
        return ""
    measure = goal.measure or need.expression
    if measure not in need.expression:
        # 截取的原话和模型产生的近义词不能拼成新的指标。
        return ""
    members = []
    for term in result.conditions:
        # 方向、来源或编辑语义不能丢，混合条件沿用完整原句。
        if (
            term.mode != "INCLUDE"
            or term.source == "SUPPLEMENT"
            or term.action
            or not term.value
            or term.value not in term.phrase
            or term.phrase not in statement
        ):
            return ""
        if term.value not in members:
            # 保持原词首次出现的次序，避免重复列举占用检索预算。
            members.append(term.value)
    return f"指标名称：{measure}。单位：{need.unit}。筛选条件：{'、'.join(members)}"


def retain_measure(result: Intent, statement: str) -> Intent:
    """
    同时覆盖有无独立角色核验的检索改写，补回原话中可以逐字定位的计量要求。
    """
    goal = result.goal
    query = result.retrievalQuery
    if goal and goal.measure and goal.measure in statement and goal.measure not in query:
        # 漏掉的计量短语优先于附加角色，不能截断已有改写中的日期或条件。
        need = goal.answer.requirement if goal.answer else None
        phrase = goal.measure
        if need and goal.measure in need.expression and need.expression in statement:
            phrase = need.expression
        if len(query) + len(phrase) < 600:
            query += "，" + phrase
    roles = retrieval_roles(result, statement)
    if roles and roles not in query and len(query) + len(roles) < 600:
        # 只改变同一次编码和可选重排的检索表述，不向计划增加字段或过滤值。
        query += "\n" + roles
    return (
        result
        if query == result.retrievalQuery
        else result.model_copy(update={"retrievalQuery": query})
    )


def ranked_measure(goal: QueryGoal | None, statement: str) -> str:
    """
    只交接原话中已定位的排序度量，不把 NONE 占位或历史未定位的词当作排行。
    """
    if (
        not goal
        or not goal.ranking
        or goal.ranking.order not in ("ASC", "DESC")
        or not goal.measure
        or goal.measure not in statement
    ):
        return ""
    return goal.measure


async def verify_roles(job: ContextJob, result: Intent, hint: dict | None) -> Intent:
    """
    只检查可能发生范围碰撞的原问。沿用意图节点许可、模型和总预算。
    """
    goal = result.goal or QueryGoal()
    if (
        not job.scoped_workflow
        or not goal.answer
        or goal.answer.mode == "KNOWLEDGE"
        or goal.filterOnly
        or goal.memberCount
        or result.scopeReference
        or (result.ambiguous and (result.ambiguity != "SCOPE" or len(result.conditions or []) != 1))
        or goal.link
        and goal.link.repeat
        or not (
            hint
            or result.conditions
            or goal.subset
            or goal.whole
            or goal.dimension
            or goal.weight
            or goal.axis
            and goal.measure
            and daily_subject(job.question, goal.measure)
        )
    ):
        # 不额外调用模型，旧请求及历史筛选回执保持不变。
        if job.scoped_workflow and not goal.filterOnly and not goal.link:
            return retain_measure(result, job.question)
        return result
    payload = {
        "statement": job.question,
        # 不把待验证的猜测当作正反方向的证据。
        "clauses": [term.phrase for term in result.conditions or []],
    }
    if hint:
        payload["operands"] = hint
    if measure := ranked_measure(goal, job.question):
        # 原话范围仍完整保留，新增的只是已定位的计量位置，不是重复猜测的新业务规则。
        payload["rankedMeasure"] = measure
    proof, _ = await generate(
        job.model,
        _SCOPE_PROMPT + json.dumps(RoleProof.model_json_schema(), ensure_ascii=False),
        json.dumps(payload, ensure_ascii=False),
        RoleProof,
    )
    return apply_proof(result, job.question, proof, hint)


def names(column: dict) -> set[str]:
    """
    只有同版正式字段名、含义和已确认别名能参加对应关系核验。
    """
    words = [column.get("meaning"), column.get("businessName"), column.get("code")]
    words.extend(re.split(r"[;；\n]", column.get("queryAliases") or column.get("aliases") or ""))
    return {word.strip() for word in words if word and word.strip()}


def grouped_member(
    term: RequestedTerm, goal: QueryGoal, question: str, domains: Iterable[dict]
) -> RequestedTerm | None:
    """
    分组对象紧随成员时，只分离已证实的原词。无依据保留原状，多个正式解释返回未决。
    """
    raw, dimension = term.value, goal.dimension
    if (
        not raw
        or not dimension
        or len(dimension) < 2
        or not raw.endswith(dimension)
        or raw == dimension
        or goal.link
        or goal.filterOnly
        or goal.memberCount
        or goal.subset
        or goal.population
        or goal.answer
        and goal.answer.requirement
        and goal.answer.requirement.kind == "SHARE"
        or term.field
        or term.replyDimension
        or term.action
        or term.source == "SUPPLEMENT"
        or term.mode != "INCLUDE"
        or covers_all(raw)
        or raw not in term.phrase
        or term.phrase not in question
    ):
        # 不把名单、否定、补答或只出现于模型改写的对象当成正向单值。
        return term
    prefix = raw[: -len(dimension)].rstrip()
    members, composed = set(), set()
    identities = {}
    for column in domains:
        # 同一修订被多段引用只算一次，不合并不同列、不同修订或不同编码。
        if column["kind"] != "COLUMN":
            continue
        labels = names(column)
        for entry in column.get("mappings", []):
            # 名称只用于核对原话，源库编码始终从选中发布的映射读取。
            key = (column["id"], column.get("revision"), column["label"], entry["code"])
            for word in names(entry):
                # 原句另有包含整段原词的正式取值，不得截去其余语义。
                if raw != word and raw in word and word in question:
                    return None
                if not prefix.startswith(word) and word != raw:
                    # 不从原词中间任意抽取一段含义。
                    continue
                # 同名值即使只有一列能匹配简称，也不能仅凭简称选列。
                identities.setdefault(word, set()).add(key)
                if word == prefix or word + "的" == prefix:
                    # 只有分组对象和可选的连接词在成员之外。
                    members.add(word)
                elif len(word) >= 2 and (tail := object_tail(prefix, word)):
                    # 只接受本列已确认名称的开头，不能任意截断限定词。
                    marker = tail.removesuffix("的").strip()
                    if marker and any(label.startswith(marker) for label in labels):
                        composed.add(word)
    # 完整命名值优先于任何拆分。
    matches = {raw} if raw in identities else members or composed
    if not identities:
        # 没有可拆分的枚举前缀时仍由常规绑定核对原词。
        return term
    if not matches or not complete_subset(question, raw):
        # 不能仅凭模型选中了某个真实编码，就忽略剩余限定、并列成员或否定方向。
        return None
    if len({key for word in matches for key in identities[word]}) != 1:
        # 已知同名冲突必须在规划前澄清，不能由错误提案打破平局。
        return None
    # 同一编码的多个别名保留最长的原词，避免遍历顺序影响回执。
    return term if raw in matches else term.model_copy(update={"value": max(matches, key=len)})


def grouped_scope(intent: Intent, question: str, domains: list[dict]) -> Intent:
    """
    选路与旧回执绑定共用同一份范围判断，原问、目标及其他条件保持不变。
    """
    if not intent.goal or not intent.goal.dimension:
        # 没有分组对象时不能剥离任何对象后缀。
        return intent
    terms = []
    for term in intent.conditions or []:
        # 已确认的分组和筛选角色分开保存，物理列仍需在选中的发布内核验。
        member = grouped_member(term, intent.goal, question, domains)
        if member is None:
            # 在候选截断或生成提案前保留重名冲突，防止误用另一字段。
            return intent.model_copy(
                update={
                    "ambiguous": True,
                    "ambiguity": "SCOPE",
                    "prompt": f"“{term.value}”指哪个字段的哪些取值？请说明要包含还是排除。",
                }
            )
        terms.append(member)
    if not terms or terms == intent.conditions:
        # 全量、排除和无法确认的原词保留已有处理方式。
        return intent
    return intent.model_copy(
        update={"conditions": terms, "ambiguous": False, "ambiguity": None, "prompt": None}
    )


class ScopeInput(BaseModel):
    """
    平台仅给出当前授权字段的确认映射，不接受模型自造值。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 正待核实的用户条件原词。
    term: RequestedTerm
    # 本次同版可用的正式字段值域。
    domains: list[Concept] = Field(repr=False)


class ScopeChoice(BaseModel):
    """
    输出必须保留被核实的字段身份和修订，不能传回任意条件。
    """

    model_config = ConfigDict(extra="forbid")
    # 保留原条件、声明全部或排除指定成员。
    role: Literal["KEEP", "ALL", "EXCLUDE"] = "KEEP"
    # 本次需要进一步核实的原始取值。
    value: str | None = None
    # 支持该判断的治理目标编号。
    id: str | None = None
    # 对应目标的确认修订。
    revision: str | None = None


def negated_atom(text: str, atom: str) -> bool:
    """
    只有原句中唯一的已发布取值可承接紧邻的否定作用域，双重否定保持未决。
    """
    if not atom or text.count(atom) != 1:
        return False
    before, _, after = text.partition(atom)
    operator = _NEGATED_OR_LIST.search(before)
    if not operator or operator[1] is None or _NEGATED_OR_LIST.search(before[: operator.start()]):
        return False
    return complete_subset(before[: operator.start()] + atom + after, atom)


async def align_scope(job: ScopeInput) -> ScopeChoice:
    """
    优先保留完整命名值；只有唯一发布域可将范围与实际取值分开。
    """
    term = job.term
    raw = term.value or term.phrase
    if (
        not raw
        or term.field
        or term.action
        or term.source != "QUESTION"
        or term.phrase.count(raw) != 1
        or len(raw) > 120
    ):
        return ScopeChoice()
    candidates = set()
    for column in job.domains:
        if column.kind != "COLUMN" or not column.mappings:
            continue
        variants = {word for entry in column.mappings for word in names(entry.model_dump())}
        if raw in variants or any(raw in word and word in term.phrase for word in variants):
            # 发布中真的存在带否定或覆盖量词的编码，不能只取内部词。
            return ScopeChoice()
        if term.mode != "EXCLUDE" and covers_all(raw):
            # 必须明确指向一个已确认名称或其唯一后缀。保留独立值与多个候选。
            keys = names(column.model_dump())
            if any(word in term.phrase for word in variants):
                return ScopeChoice()
            for key in keys:
                # 只接受完整字段或其唯一后缀，并核实同名真实编码。
                for size in range(min(len(key), len(raw) - 2), 1, -1):
                    phrase = raw[: size + 2]
                    if key.endswith(phrase[2:]) and (phrase == raw or term.value is None):
                        candidates.add(("ALL", phrase, column.id, column.revision))
                        break
        for word in variants:
            if word not in raw or not negated_atom(term.phrase, word):
                continue
            # 控制拆分不得截断同一原话中的更长真实值。
            if any(
                word != longer and word in longer and longer in term.phrase for longer in variants
            ):
                continue
            candidates.add(("EXCLUDE", word, column.id, column.revision))
    if len(candidates) != 1:
        return ScopeChoice()
    role, value, identity, revision = candidates.pop()
    return ScopeChoice(role=role, value=value, id=identity, revision=revision)


class ScopeBinding(BaseModel):
    """
    原问、冻结意图与授权值域组成一次可恢复的范围绑定。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 需要核验条件归属的问题原文。
    question: str = Field(min_length=1, max_length=1210, repr=False)
    # 当前节点已经识别的完整意图。
    intent: Intent
    # 已获准参与核验的字段与编码集合。
    domains: list[Concept] = Field(repr=False)


async def bind_scope(job: ScopeBinding) -> Intent:
    """
    保留歧义、复合目标和补充原貌。只有唯一的同版值域可以消解单项范围。
    """
    intent = job.intent
    goal = intent.goal
    if (
        not goal
        or not goal.answer
        or not goal.answer.requirement
        or goal.answer.requirement.kind == "SHARE"
        or goal.population
        or intent.scopeReference
        or goal.memberCount
        or goal.filterOnly
        or intent.ambiguity not in (None, "SCOPE")
        or len(intent.conditions or []) != 1
    ):
        return intent
    term = intent.conditions[0]
    if job.question.count(term.phrase) != 1:
        return intent
    if goal.dimension:
        # 候选截断前的值域没有发布编号，仅用于识别或消解歧义。
        # 保留完整原词到选版后，防止成员列落出窗口后把缩短的名称当成另一列的自由文本。
        scoped = grouped_scope(intent, job.question, [c.model_dump() for c in job.domains])
        if scoped != intent:
            return scoped.model_copy(update={"conditions": intent.conditions})
    choice = await align_scope(ScopeInput(term=term, domains=job.domains))
    value = choice.value
    if not value or term.phrase.count(value) != 1:
        return intent
    # 真实同名编码优先，禁止消除有独立意义的值或把重名值绑定到任一字段。
    matches = {
        (field.id, field.revision, entry.code)
        for field in job.domains
        for entry in field.mappings
        if value in names(entry.model_dump())
    }
    whole = choice.role == "ALL"
    if whole:
        if matches or term.value and term.value != value:
            return intent
    elif len(matches) != 1 or next(iter(matches))[:2] != (choice.id, choice.revision):
        return intent
    aligned = goal.model_copy(
        update={
            "subset": None if goal.subset and value in goal.subset else goal.subset,
            "whole": value if whole else goal.whole,
        }
    )
    condition = term.model_copy(update={"value": value, "mode": "INCLUDE" if whole else "EXCLUDE"})
    return intent.model_copy(
        update={
            "goal": aligned,
            "conditions": [condition],
            "ambiguous": False,
            "ambiguity": None,
        }
    )


def independent_unit(unit: str, measure: str | None, text: str) -> str:
    """
    单位必须有独立原文位置。只有一次出现且属于度量名称的部分不能承担两个角色。
    """
    if temporal_only(text, unit):
        return ""
    if unit and measure and measure in text and measure.endswith("多少" + unit):
        # 疑问词后是明确的计量位置，与指标名称中碰巧含有的同字区分。
        return unit
    if unit and measure and unit in measure and measure in text and text.count(unit) == 1:
        return ""
    return unit


def required_program(requirement: Requirement) -> str | None:
    """
    从已经核实的运算角色得到所需能力。
    候选限额和规划共用这份要求，不能只在截断之后检查。
    """
    if requirement.kind == "SHARE":
        # 分子的集合关系与直接引用的普通比率分开。
        return {"EXCLUDE": "MISSING_SHARE_EXCLUSION", "UNION": "MISSING_SHARE_UNION"}.get(
            requirement.numerator
        )
    return {"COUNT_ROWS": "MISSING_ROW_GRAIN", "SUM_ONCE": "MISSING_SUM_GRAIN"}.get(
        requirement.kind
    )


def unavailable(job: ModelJob) -> Plan | None:
    """
    对照本轮授权目录的运算能力，不以空白口径假定可执行。
    """
    goal = job.goal
    requirement = goal.answer.requirement if goal and goal.answer else None
    if not requirement or not job.evidence or goal.answer.mode == "KNOWLEDGE":
        return None
    if requirement.expression and requirement.expression not in job.question:
        # 历史角色失去原文支持时不能改用自己的运算。
        return Plan(decision="NO_KNOWLEDGE")
    if requirement.kind == "SEQUENCE":
        # 当前表达式没有跨行事件排序运算。用户已经明确顺序，继续追问不能弥补能力缺口。
        return Plan(decision="NO_KNOWLEDGE")
    if reason := required_program(requirement):
        # 由绑定节点对照正式运算树确认是否仍有缺口。
        return Plan(decision=reason)

    for snippet in job.evidence:
        concepts = (snippet.get("semantic") or {}).get("concepts", [])
        columns = {item["id"]: item for item in concepts if item["kind"] == "COLUMN"}
        # 占比只能在条件列及真实编码都可核验时判断总体是否与公式冲突。
        for metric in concepts:
            tree = metric.get("expression") or {}
            if metric["kind"] != "METRIC" or tree.get("operator") != "DIVIDE":
                continue
            left, right = tree["arguments"]
            if (
                goal.weight
                and goal.weight in job.question
                and goal.measure == metric.get("label")
                and right.get("operator") == "SUM"
            ):
                # 分母列由已确认公式确定，不从输出单位反推权重。
                denominator = columns.get(right["arguments"][0].get("value"))
                if (
                    denominator
                    and (allowed := names(denominator))
                    and not any(n.endswith(goal.weight) for n in allowed)
                ):
                    return Plan(decision="MISSING_WEIGHT_BASIS")
            if requirement.kind != "SHARE" or left.get("operator") != "COUNT_DISTINCT":
                continue
            test = left["arguments"][0]
            if test.get("operator") != "WHEN_EQUAL":
                continue
            field = columns.get(test["arguments"][0]["value"], {})
            variants = {word for mapping in field.get("mappings", []) for word in names(mapping)}
            if goal.subset:
                # 按同一条件列的确认编码计数，不能把同一编码的两个别名当作两个状态。
                matches = {
                    mapping["code"]
                    for mapping in field.get("mappings", [])
                    if any(word in goal.subset for word in names(mapping))
                }
                if (
                    len(matches) == 1
                    and goal.subset not in variants
                    and any(negated_atom(goal.subset, word) for word in variants)
                ):
                    return Plan(decision="MISSING_SHARE_EXCLUSION")
                if len(matches) > 1 and goal.subset not in variants:
                    return Plan(decision="MISSING_SHARE_UNION")
            if goal.population and any(word in goal.population for word in variants):
                return Plan(decision="MISSING_SHARE_BASE")
        if requirement.unit and requirement.unit in job.question and goal.measure:
            units = {
                rules["unit"]
                for metric in snippet.get("metrics", [])
                if metric.get("name") == goal.measure
                and (rules := metric.get("metricRules"))
                and rules.get("unitMode") == "FIXED"
                and rules.get("unit")
            }
            if (
                len(units) == 1
                and requirement.unit not in units
                and any(requirement.unit.endswith(unit) for unit in units)
            ):
                return Plan(decision="MISSING_UNIT_SCALE")
    return None
