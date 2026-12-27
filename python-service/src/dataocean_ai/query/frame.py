"""执行前由 Python 统一确定话题、日历、表限定和历史承接，禁止通过模型扩展范围。"""

import re
from datetime import date
from typing import Literal, Self

from pydantic import BaseModel, ConfigDict, Field, model_validator

from dataocean_ai.query.calendar_scope import (
    DAY_SWITCH,
    CalendarInput,
    CalendarScope,
    calendar_scope,
    date_only_question,
)
from dataocean_ai.query.contracts import Plan
from dataocean_ai.query.history import HistoryDecision, HistoryInput, Prior, resolve_history

# 沿用原有话题切换语法。只有明确声明换题才截断已获准的历史。
_TOPIC = re.compile(
    r"^\s*(?:换(?:个|一个|一道)问题|(?:另|再)问(?:个|一个)问题|新问题|换(?:个|一个)话题)[，,。.？?!！：:\s]"
)
_IDENTIFIER = r'("(?:[^"]|"")+"|[A-Za-z_][A-Za-z0-9_$]*)'
_TABLE = re.compile(
    rf'(?<![A-Za-z0-9_$."]){_IDENTIFIER}\s*\.\s*{_IDENTIFIER}(?![A-Za-z0-9_$"]|\s*\.\s*["A-Za-z_])'
)
_TABLE_PROMPT = "有多个符合条件的同名表。请用模式名.表名指定要查询的表。"
_DATE_PROMPT = "上一轮无法确定要调整的日期条件。请说明要调整哪一列，如有新日期请一并给出。"
_WEEK_PROMPT = "请确认上周需要逐日查询的指标。"


class TableName(BaseModel):
    """表标识只是目录中的查找目标，不能直接进入 SQL。"""

    model_config = ConfigDict(extra="forbid", frozen=True, populate_by_name=True)
    namespace: str = Field(alias="schema", min_length=1, max_length=128)
    table: str = Field(min_length=1, max_length=128)


class MemoryEntry(BaseModel):
    """由 Java 核验过的同一账号同一来源的执行事实。"""

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    requestId: str  # noqa: N815
    question: str | None = None
    supplement: str | None = None
    plan: Plan


class Memory(BaseModel):
    """有界上下文不包含源数据结果。"""

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    timeAnchor: str  # noqa: N815
    recent: list[MemoryEntry] = Field(max_length=5)
    earlier: list[MemoryEntry] = Field(max_length=10)


class FrameInput(BaseModel):
    """本轮真实提问和已获授权的记忆。"""

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    question: str = Field(min_length=1, max_length=600)
    supplement: str | None = None
    prompt: str | None = None
    memory: Memory


class Frame(BaseModel):
    """跨阶段只能返回已有工具和冻结记忆中的一个连续后缀。"""

    model_config = ConfigDict(extra="forbid", strict=True)
    calendar: CalendarScope
    history: HistoryDecision
    targets: list[TableName]
    # 只有明确的换题边界才截断上下文。
    first: int | None = None
    earlier: list[str] = Field(max_length=10)
    # 能力缺口使用明确的动作编码，将停止原因随 JSON 一并交给平台。
    action: Literal["UNDERSTAND", "RECALL", "WAIT", "UNSUPPORTED_TIME_WINDOWS"]
    clarification: str | None = None

    @model_validator(mode="after")
    def check_time_action(self) -> Self:
        """
        Python 核验时间能力决定与完整意图一致，避免平台复刻业务判断。
        """
        if (self.action == "UNSUPPORTED_TIME_WINDOWS") != self.calendar.multiple_windows:
            # 不允许将尚未确认的多窗口当作可继续执行的上下文。
            raise ValueError("时间意图与执行决定不一致")
        return self


def tables(text: str | None) -> list[TableName]:
    """按完整标识提取模式和表，参数、引号和点号都不参与任何 SQL 拼接。"""

    def identifier(value: str) -> str:
        """恢复引用标识符内的双引号。"""
        return value[1:-1].replace('""', '"') if value.startswith('"') else value

    return list(
        dict.fromkeys(
            TableName(namespace=identifier(m[1]), table=identifier(m[2]))
            for m in _TABLE.finditer(text or "")
        )
    )


def compact(memory: Memory) -> list[str]:
    """同一指标和运算只保留最近一次计划，已被近期条件替换的更早轮次不进入摘要。"""

    def key(turn: MemoryEntry):
        """物理列的顺序属于已确认的公式身份。"""
        plan = turn.plan
        return (
            plan.binding,
            plan.metric,
            plan.operation,
            tuple((c.table, c.column) for c in plan.fields),
        )

    recent = {key(turn): turn.plan for turn in memory.recent}
    older = {key(turn): turn.requestId for turn in memory.earlier}
    result = []
    for turn in memory.earlier:
        if older[key(turn)] != turn.requestId:
            continue
        newer = recent.get(key(turn))
        if newer and (
            newer == turn.plan
            or any(
                left.field == right.field and left.value != right.value
                for left in turn.plan.filters
                for right in newer.filters
            )
        ):
            continue
        result.append(turn.requestId)
    return result


async def frame(job: FrameInput) -> Frame:
    """一次给出历史来源与日历结论。相邻日和换月不能借用其它会话。"""
    turns = job.memory.recent
    first = (
        len(turns)
        if _TOPIC.match(job.question)
        else next(
            (i for i in reversed(range(len(turns))) if _TOPIC.match(turns[i].question or "")), None
        )
    )
    previous = turns[-1] if turns and first != len(turns) else None
    year = None
    if previous and previous.plan.time and date_only_question(job.question):
        # 日期短问只能继承同一已执行历史窗口的唯一年份。
        time = previous.plan.time
        if time.start and time.end and time.start[:4] == time.end[:4]:
            year = int(time.start[:4])
    calendar = await calendar_scope(
        CalendarInput(
            anchor=job.memory.timeAnchor,
            question=job.question,
            supplement=job.supplement,
            reference_year=year,
        )
    )
    if previous and previous.plan.time and not job.supplement and calendar.needsMonth:
        # 只承接最近已授权单月中的明确换日请求，跨月、非法日期仍走原澄清。
        window = previous.plan.time
        switch = DAY_SWITCH.fullmatch(job.question)
        if switch and window.start and window.end and window.start[:7] == window.end[:7]:
            # 不把缺年月的日号接到今天，也不把月底溢出折算成下月。
            try:
                day = date.fromisoformat(window.start).replace(day=int(switch[1]))
            except ValueError:
                # 保留原始待补年月的状态。
                pass
            else:
                # 日历与历史共用唯一换日结论，后续仍需复核原绑定和权限。
                calendar = calendar.model_copy(
                    update={"kind": "DAY", "start": day, "end": day, "needsMonth": False}
                )
    prior = (
        Prior(
            requestId=previous.requestId,
            question=previous.question or "",
            metric=previous.plan.metric,
            time=previous.plan.time,
            filtered=bool(previous.plan.filters),
        )
        if previous
        else None
    )
    reply = (
        {_TABLE_PROMPT: "TABLE", _DATE_PROMPT: "ADJACENT", _WEEK_PROMPT: "WEEK"}.get(
            job.prompt, "OTHER"
        )
        if job.supplement
        else "NONE"
    )
    history = await resolve_history(
        HistoryInput(
            question=job.question,
            supplement=job.supplement,
            reply=reply,
            calendar=calendar,
            prior=prior,
        )
    )
    clarification = None
    if history.kind == "ASK_MONTH":
        clarification = "请确认要查询的完整年月。" if prior else "这个月你想查看哪个指标？"
    elif calendar.needsMonth and not job.supplement:
        clarification = "请确认要查询的完整年月。"
    elif history.kind == "WEEK" and not prior:
        clarification = "上周你想查什么指标？请说明要统计的范围。"
    elif history.kind == "ADJACENT" and not prior:
        clarification = "你想查什么数据？请说明统计对象和时间范围。"
    elif (
        not prior
        and not job.supplement
        and calendar.kind == "DAY"
        and date_only_question(job.question)
    ):
        # 上轮未交付或跨主题时不能从检索排行中任选一个指标来回答日期短问。
        clarification = "这一天你想查看哪个指标？"
    action = (
        "RECALL"
        if history.kind in ("ADJACENT", "MONTH", "WEEK")
        or history.kind == "CHANGE_DATE"
        and date_only_question(job.question)
        else "UNDERSTAND"
    )
    if calendar.multiple_windows:
        # 完整时间要求超过当前执行能力，结束本轮而不申请规划工具。
        action = "UNSUPPORTED_TIME_WINDOWS"
        clarification = None
    elif clarification:
        # 保留原有日期和历史缺项的澄清路径。
        action = "WAIT"
    return Frame(
        calendar=calendar,
        history=history,
        targets=tables(job.supplement) or tables(job.question),
        first=first,
        earlier=compact(job.memory) if first is None else [],
        action=action,
        clarification=clarification,
    )
