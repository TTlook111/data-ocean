"""
统一的业务绑定与计划展开入口。保留旧回执协议，不依赖原文匹配或模型生成计划。
"""

from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, SerializerFunctionWrapHandler, model_serializer

from dataocean_ai.query.calendar_scope import CalendarScope
from dataocean_ai.query.contracts import (
    FIELD_OPS,
    FORMAL_OPS,
    Changes,
    Condition,
    Intent,
    Plan,
    QueryGoal,
    RequestedTerm,
)
from dataocean_ai.query.engine import combine, expand, select, temporary
from dataocean_ai.query.frame import Frame, FrameInput
from dataocean_ai.query.graph_plan import graph_plan
from dataocean_ai.query.members import Unresolved, alternative
from dataocean_ai.query.temporal import state_plan
from dataocean_ai.query.terms import Evidence, fields


class MemberQuery(BaseModel):
    """
    两个候选都必须来自同一原始值和已发布维度。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 已绑定的用户筛选，不能扩展到其他字段。
    condition: Condition
    # 由同一原词派生的候选片段。
    candidate: str = Field(min_length=1, max_length=120)
    # 名录要多核实是否存在两条同名记录，普通类别只确认存在。
    lookupMode: Literal["TEXT", "DIRECTORY"] | None = None  # noqa: N815


class Presence(BaseModel):
    """
    授权源仅回传两个等值条件的存在性。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 原取值是否存在。
    original: bool
    # 候选值是否存在。
    candidate: bool
    # 来源只报告是否发现重名，不传回计数。
    ambiguous: bool | None = None


class Input(BaseModel):
    """
    只允许本次已选版本或同一会话的上一轮正式计划。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 本轮已核验的话题、历史和日历范围。
    frame: Frame
    # 原问、补答及可承接的会话记忆。
    context: FrameInput
    # 同一授权范围内召回的正式定义。
    evidence: list[Evidence] = Field(min_length=1, max_length=8)
    # 问题理解节点提取的用户要求。
    intent: Intent | None = None
    # 仅限已核权后的第二次绑定。
    presence: Presence | None = None
    # 等待核实的模型计划，历史复用时可以省略。
    draft: Plan | None = None

    @model_serializer(mode="wrap")
    def stable_request(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        无取证事实的已登记请求须沿用原始输入指纹。
        """
        payload = handler(self)
        if self.presence and self.presence.ambiguous is None:
            payload["presence"].pop("ambiguous", None)
        if self.presence is None:
            payload.pop("presence", None)
        return payload


class Resolution(BaseModel):
    """
    明确返回调用规划、等待、拒绝或已完成的计划。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 不能表达完整时间范围时返回明确的能力缺口编码。
    action: Literal["PLAN", "WAIT", "READY", "GAP", "UNSUPPORTED_TIME_WINDOWS"]
    # 可选取证请求，不能把建议的片段直接当作正式条件。
    lookup: MemberQuery | None = None
    # 只有准备就绪的决定才携带可执行计划。
    plan: Plan | None = None
    # 需要用户补充的未确认事项。
    prompt: str | None = Field(default=None, max_length=180)
    # 本轮实际使用的获准历史请求。
    previousId: str | None = None  # noqa: N815
    # 复用计划时同时锁定上一轮实际表和关联修订。
    retain: bool = False
    # 经逐项核验的用户条件，独立于指标自带的固定限制。
    conditions: list[Condition] = Field(default_factory=list, max_length=8)


def wait(prompt: str) -> Resolution:
    """
    已填条件不进入下一次追问。
    """
    return Resolution(action="WAIT", prompt=prompt)


def primary(job: Input, *, verify_text: bool = False) -> Resolution | None:
    """入口先核实历史身份，传递已冻结的结构，不把原问题、提示词或提案交给展开函数。"""
    intent = job.intent
    if not intent or not intent.changes or not intent.goal or intent.ambiguous:
        return None
    if job.context.supplement and not verify_text:
        return None
    link = intent.goal.link
    previous = None
    if link:
        matches = [
            entry.plan for entry in job.context.memory.recent if entry.requestId == link.requestId
        ]
        if len(matches) != 1:
            return Resolution(action="GAP")
        previous = matches[0]
    return expand_request(
        intent.goal,
        intent.changes,
        intent.conditions or [],
        job.evidence,
        job.frame.calendar,
        previous,
        job.presence,
        verify_text,
    )


def expand_request(
    goal: QueryGoal,
    change: Changes,
    terms: list[RequestedTerm],
    evidence: list[Evidence],
    calendar: CalendarScope,
    previous: Plan | None,
    presence: Presence | None,
    verify_text: bool,
) -> Resolution | None:
    """按受限表达式、时态或基础指标展开，所有分支只读结构化来源和获准的历史计划。"""
    if change.output == "RAW" or (
        goal.answer and goal.answer.calculations and change.output == "VALUE"
    ):
        return None
    link = goal.link
    label = goal.measure or (previous.metric if previous else None)
    if not label:
        return None
    try:
        if change.output in {"STATE_END", "STATE_AVG"}:
            # 状态口径不允许退化为普通跨期求和。
            return Resolution(
                action="READY",
                plan=state_plan(evidence, goal, change, terms, calendar),
            )
        if change.output == "ANALYSIS":
            # 业务计算图只允许在证据齐全时进入编译。
            graph, scope_terms = graph_plan(evidence, goal, change, terms, calendar)
            return Resolution(action="READY", plan=graph, conditions=scope_terms)
        if change.output in ("DIVIDE", "SUBTRACT"):
            # 只使用已确认的分支计划，绝不让模型提供物理子查询。
            combined = combine(evidence, goal, change, terms, calendar)
            return Resolution(action="READY", plan=combined)
        scope = previous.binding if previous else None
        definition = select(evidence, label, scope)
        if change.output in FIELD_OPS or (
            previous and previous.operation in FIELD_OPS and not goal.measure
        ):
            # 正式指标与字段同名时必须先消歧，不能隐式删除固定规则。
            if definition:
                return wait("请区分正式指标与本次计算的原始字段。")
            operation = change.output if change.output in FIELD_OPS else previous.operation
            definition = temporary(evidence, label, scope, operation)
        if not definition or definition.rules.get("operation") not in (
            *FORMAL_OPS,
            *FIELD_OPS,
        ):
            # 未识别到正式口径时仍需按授权候选进行概念定位。
            return None
        if definition.rules.get("unitMode") != "FIXED" or not definition.rules.get("dateField"):
            return None
        plan, conditions = expand(definition, goal, change, terms, calendar, previous)
        lookup = None
        if len(conditions) == 1 and not conditions[0].exclude and not conditions[0].member:
            # 仅对本轮明确提出的单值维度核实名称边界。重用历史不重复探测。
            original = conditions[0]
            facts = [fact for col, fact in fields(definition.evidence) if col == original.field]
            labels = {f["businessName"] for f in facts if f.get("businessName")}
            source = next((term for term in terms if term.value == original.value), None)
            candidate = alternative(original.value, labels)
            mode = None
            if verify_text and source and change.output == "VALUE":
                # 两次独立提取的同一名称边界只作为候选，仍需真实取值证明。
                if source.boundary and original.value.startswith(source.boundary):
                    candidate = source.boundary
                mode = (
                    "DIRECTORY"
                    if all(original.field.table != c.table for c in plan.fields)
                    else "TEXT"
                )
                candidate = candidate or original.value
            if (
                candidate
                and facts
                and all(not f.get("mappings") for f in facts)
                and any(t.value == original.value and t.source != "SUPPLEMENT" for t in terms)
            ):
                if presence is None:
                    lookup = MemberQuery(condition=original, candidate=candidate, lookupMode=mode)
                elif presence.ambiguous or (mode == "DIRECTORY" and presence.ambiguous is None):
                    return wait("该名称未能唯一定位，请提供能区分对象的正式名称。")
                elif presence.original == presence.candidate:
                    return wait("名称无法唯一定位，请提供该对象的正式名称。")
                elif presence.candidate:
                    # 仅在完整名称不存在、短名称存在时按正式候选重新绑定。
                    conditions = [original.model_copy(update={"value": candidate})]
                    plan = plan.model_copy(update={"filters": conditions + definition.fixed})
        return Resolution(
            action="READY",
            plan=plan,
            lookup=lookup,
            conditions=conditions,
            previousId=link.requestId if link else None,
            retain=bool(previous and previous.metric == plan.metric),
        )
    except Unresolved as error:
        return wait(str(error))
    except (ValueError, OverflowError):
        # 不能表达的范围不进入技术修复或旧句式分支。
        return Resolution(action="GAP")
