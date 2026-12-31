"""
基于平台已经授权的本人同源计划决定回指，不能检索或猜测其它会话。
"""

import re
from datetime import date, timedelta
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field

from dataocean_ai.query.calendar_scope import (
    _MONTH_ONLY,
    CalendarScope,
    date_only_question,
    has_date,
    month_offset,
)
from dataocean_ai.query.contracts import TimeSelection


class Prior(BaseModel):
    """
    只保留确定历史意图所需的已执行计划摘要。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 最近可承接的请求编号。
    requestId: str = Field(min_length=1, max_length=36)  # noqa: N815
    # 上一轮已执行的问题原文。
    question: str = Field(repr=False)
    # 已核对的历史统计指标。
    metric: str | None
    # 上次实际使用的业务时间窗口。
    time: TimeSelection | None
    # 上次查询是否带有过滤条件。
    filtered: bool


class HistoryInput(BaseModel):
    """
    从冻结的日历和确认历史识别本轮明确要求的变化。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 当前轮原问。
    question: str = Field(max_length=600, repr=False)
    # 用户针对上轮提示提供的补答。
    supplement: str | None = Field(max_length=600, repr=False)
    # 本次补答对应的澄清类型。
    reply: Literal["NONE", "TABLE", "ADJACENT", "WEEK", "OTHER"]
    # 已确定的当前日期范围。
    calendar: CalendarScope
    # 本次可承接的上一轮查询信息。
    prior: Prior | None
    # 原句中明确要求回指的片段。
    referenceClause: str | None = None  # noqa: N815


class HistoryDecision(BaseModel):
    """
    确定改动范围。只有 Java 验过发布与血缘后，才可据此复用。
    """

    model_config = ConfigDict(extra="forbid")
    # 实际承接的历史请求编号。
    previousId: str | None = None  # noqa: N815
    # 保留或变更历史范围的方式。
    kind: Literal[
        "NEW", "ASK_MONTH", "MONTH", "ADJACENT", "WEEK", "KEEP_DATE", "KEEP_SCOPE", "CHANGE_DATE"
    ] = "NEW"
    # 承接后统计窗口的首日。
    start: date | None = None
    # 承接后统计窗口的末日。
    end: date | None = None
    # 相邻日期或月份的移动方向。
    offset: Literal[-1, 1] | None = None
    # 需要结合历史列核实的简短取值。
    shortValue: str | None = None  # noqa: N815
    # 是否包含明确的承接意图。
    continuation: bool = False
    # 交给后续检索使用的问题文本。
    search: str = Field(max_length=2000, repr=False)


# 短问必须完整匹配。句中出现同一片段不能抹掉其它指标或范围。
_ADJACENT = re.compile(
    r"\s*(?:那(?:么)?|再)?\s*(?:(?:往|向)?([前后上下])(?:一|1)天|次日|翌日|第(?:二|2)天)"
    r"\s*(?:呢|的呢)?[？?。.!！\s]*"
)
_WEEK = re.compile(r"\s*(?:那(?:么)?\s*)?上(?:周|个星期)(?:的)?(?:呢)?[？?。.!！\s]*")
_MONTH_SHIFT = re.compile(
    r"(?:以(?:上一轮|上轮|上次|刚才)(?:的(?:月份|时间范围|统计月份))?为基准[，,\s]*)?"
    r"(?:再)?(?:向|往)?([前后])(?:移|挪)(?:动)?(?:一|1)个(?:自然)?月(?:呢)?[？?。.!！\s]*"
)
_SHORT = re.compile(r"\s*(?:那(?:么)?|换成)\s*([\w -]{1,40}?)\s*呢[？?。\s]*")
# 纯替换短问只提供候选值，须由原历史列和本次正式值域共同核定。
REPLACEMENT = re.compile(
    r"\s*(?:(?:如果|假如|要是)\s*)?(?:再|只把|把)?(?P<field>\w{1,16}?)?(?:换成|换为|改为|改成|改回)"
    r"(?P<value>[\w-]{1,40}?)(?:[，,]\s*(?:时间不动|日期不变|时间不变|沿用上次口径|其他不变))?"
    r"(?:呢)?[。？！?!\s]*"
)
_KEEP = re.compile(r"(?:其他|其余|剩下的)条件(?:照旧|沿用|一样|不变)")
_DATE = re.compile(
    r"(?:同一|相同|原|之前的|上次的|刚才的)(?:天|日期|业务日|时间段|日期区间)|时间不变|日期不变|还是那天"
)
_CONTINUE = re.compile(
    r"这个|那个|这款|那款|那件|同一|同款|同样|继续|刚才|上一轮|原来|[前后上下][一1]天"
)


def month_window(match: re.Match, prior: Prior | None) -> date | None:
    """
    跨年时只能使用唯一匹配的端点年份，不能猜当前年份。
    """
    if not prior or not prior.time or not prior.time.start or not prior.time.end:
        return None
    try:
        month = int(match[2])
        left, right = date.fromisoformat(prior.time.start), date.fromisoformat(prior.time.end)
        years = {left.year, right.year}
        if match[1]:
            return date(int(match[1]), month, 1)
        if len(years) > 1:
            years = {point.year for point in (left, right) if point.month == month}
        if len(years) == 1:
            return date(years.pop(), month, 1)
    except ValueError:
        return None
    return None


def shifted_month(window: TimeSelection | None, offset: int) -> tuple[date, date] | None:
    """
    只移动完整的单个自然月。截断区间、按天趋势及越界日期都不能扩成整月。
    """
    if not window or window.mode != "RANGE" or not window.start or not window.end:
        return None
    try:
        origin = date.fromisoformat(window.start)
        if origin.day != 1 or date.fromisoformat(window.end) != month_offset(origin, 1) - timedelta(
            days=1
        ):
            return None
        start = month_offset(origin, offset)
        return start, month_offset(start, 1) - timedelta(days=1)
    except (ValueError, OverflowError):
        return None


async def resolve_history(job: HistoryInput) -> HistoryDecision:
    """
    承接明确的上轮目标。只要本轮并非单独换时间，就保留独立意图识别。
    """
    prior = job.prior
    combined = job.question + ("\n补充：" + job.supplement if job.supplement else "")
    search = combined
    if prior:
        # 检索扩写保留原问题，不能把上轮筛选偷换成本轮用户条件。
        search += f"\n同源上轮：{prior.question}\n已确认指标：{prior.metric or ''}"
    result = HistoryDecision(previousId=prior.requestId if prior else None, search=search)
    text = job.question.strip()
    if job.referenceClause:
        # 只有经意图核验的完整前缀才能被分离。
        tail = text.removeprefix(job.referenceClause).lstrip()
        if not text.startswith(job.referenceClause) or not tail or tail[0] not in "，,\n":
            return result
        text = tail[1:]
    if not job.supplement and (month := _MONTH_ONLY.fullmatch(text)):
        start = month_window(month, prior)
        if not start or start.year == 9999 and start.month == 12:
            return result.model_copy(update={"kind": "ASK_MONTH"})
        return result.model_copy(
            update={
                "kind": "MONTH",
                "start": start,
                "end": month_offset(start, 1) - timedelta(days=1),
                "continuation": True,
            }
        )
    if job.referenceClause:
        return result
    if job.reply in ("NONE", "TABLE"):
        if (
            not job.supplement
            and not job.calendar.start
            and (shift := _MONTH_SHIFT.fullmatch(text))
        ):
            # 单纯的相邻月短问沿用已经核准的上轮，含新业务条件的长句仍走意图识别。
            period = shifted_month(prior.time if prior else None, -1 if shift[1] == "前" else 1)
            if not period:
                return result.model_copy(update={"kind": "ASK_MONTH"})
            return result.model_copy(
                update={"kind": "MONTH", "start": period[0], "end": period[1], "continuation": True}
            )
        if _WEEK.fullmatch(text):
            monday = job.calendar.anchor - timedelta(days=job.calendar.anchor.weekday() + 7)
            return result.model_copy(
                update={
                    "kind": "WEEK",
                    "start": monday,
                    "end": monday + timedelta(days=6),
                    "continuation": True,
                }
            )
        if match := _ADJACENT.fullmatch(text):
            # 若历史只有日期筛选，实际日期列须由 Java 在受控目录上定位。
            offset = -1 if match[1] in ("前", "上") else 1
            return result.model_copy(
                update={"kind": "ADJACENT", "offset": offset, "continuation": True}
            )
    if not prior:
        return result
    if date_only_question(text) and job.calendar.kind == "DAY":
        # 已解析的单日短问直接沿用同源执行，不能再把月份交给模型选择。
        return result.model_copy(update={"kind": "CHANGE_DATE", "continuation": True})
    keep = bool(_KEEP.search(combined))
    dated = job.calendar.kind != "NONE" or bool(
        re.search(r"今天|今日|当天|本日|现在|当前|实时", combined)
    )
    if job.reply in ("ADJACENT", "WEEK") or keep and dated:
        match = _ADJACENT.fullmatch(text)
        offset = None
        if job.reply == "ADJACENT" and match and not has_date(job.supplement or ""):
            offset = -1 if match[1] in ("前", "上") else 1
        return result.model_copy(
            update={"kind": "CHANGE_DATE", "offset": offset, "continuation": True}
        )
    if not dated and (keep or _DATE.search(combined)):
        return result.model_copy(
            update={"kind": "KEEP_SCOPE" if keep else "KEEP_DATE", "continuation": True}
        )
    if not dated and not job.supplement and prior.filtered:
        # 有明确字段时须在轮次选择中核对，避免把另一维度的值沿用到旧列。
        if (edit := REPLACEMENT.fullmatch(text)) and not edit["field"]:
            result.shortValue = edit["value"]
        # 沿用原有疑问句的取值位置，不截短包含空格的业务编码。
        elif short := _SHORT.fullmatch(text):
            result.shortValue = short[1].strip() or None
    result.continuation = bool(result.shortValue or _CONTINUE.search(combined))
    return result


class HistoricalField(BaseModel):
    """
    实际执行的筛选序号和该发布已确认的字段名称，不需要传送筛选值。
    """

    model_config = ConfigDict(extra="forbid")
    # 条件在上一轮计划中的位置。
    index: int = Field(ge=0)
    # 允许识别该字段的已确认名称。
    names: list[str]
    # 上轮是否排除了这个取值。
    excluded: bool


class ReferenceInput(BaseModel):
    """
    只在本轮重新核权的筛选集合中定位。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 用户指代的原筛选维度。
    dimension: str = Field(min_length=1, max_length=80)
    # 同一发布内可供回指的历史条件。
    fields: list[HistoricalField]


class ReferenceChoice(BaseModel):
    """
    没有唯一依据时不得任取一项。
    """

    # 唯一命中的历史条件位置，歧义时留空。
    index: int | None = None


async def select_reference(job: ReferenceInput) -> ReferenceChoice:
    """
    按真实筛选身份去重；同名多值或排除条件不能作为肯定的单值回指。
    """
    targets = {job.dimension.casefold(), (job.dimension + "名称").casefold()}
    matches = [
        field
        for field in job.fields
        if any(name.strip().casefold() in targets for name in field.names)
    ]
    if len({field.index for field in matches}) != 1 or any(field.excluded for field in matches):
        return ReferenceChoice()
    return ReferenceChoice(index=matches[0].index)
