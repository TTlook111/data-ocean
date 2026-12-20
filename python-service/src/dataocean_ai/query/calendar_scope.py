"""将用户的时间表达相对于请求接受时刻归一。未知复合范围留给受约束的规划。"""

import re
from datetime import date, timedelta
from typing import Literal
from zoneinfo import ZoneInfo

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field


class CalendarInput(BaseModel):
    """时间解析只能使用冻结时钟和本轮两段原话。"""

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    anchor: AwareDatetime
    question: str = Field(min_length=1, max_length=600, repr=False)
    supplement: str | None = Field(default=None, max_length=600, repr=False)
    qualifier: str | None = Field(default=None, max_length=120, repr=False)
    # 仅日期回指时使用已执行窗口唯一确定的年份。
    reference_year: int | None = Field(default=None, ge=1, le=9999)


class CalendarScope(BaseModel):
    """返回闭区间；按月比较的两个日期分别表示基准月和目标月的首日。"""

    model_config = ConfigDict(extra="forbid")
    anchor: date
    kind: Literal["NONE", "MODEL", "DAY", "RANGE", "MONTH", "COMPARE", "INVALID"] = "NONE"
    start: date | None = None
    end: date | None = None
    daily: bool = False
    total: bool = False
    needsMonth: bool = False  # noqa: N815
    restated: bool = False


# 日期的词法边界与旧协议一致。编号、食品名称和量词不能被截取为日期。
_LEFT = r"(?<![A-Za-z0-9_./-])"
_END = (
    r"(?=\s*(?:$|[，。！？、,;；:：.!?）)]|的|当天|当日|那天|还有"
    r"|呢|吗|呀|吧|有多少|是多少|至|到|之前|之后|以前|以后|以来|上午|下午|晚上|早上|凌晨))"
)
_EXACT = re.compile(
    _LEFT
    # 年月已经完整定位时，日和号具有相同的词法边界，不能再只截取前面的年月。
    + r"(?:(\d{4})([-/.])(\d{1,2})\2(\d{1,2})|(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号])"
    + r"(?![A-Za-z0-9_/-]|\.\d)"
)
# 省略年份的月日仍是单日，必须完整保留日号，不能退化成整月。
_PARTIAL_DAY = re.compile(
    _LEFT + r"(\d{1,2})\s*月\s*(\d{1,2})\s*(?:日|号" + _END + r")" + r"(?![A-Za-z0-9_/-]|\.\d)"
)
_TAIL = re.compile(r"\s*(?:至|到|—|–|~|～)\s*(\d{1,2})\s*(?:日|号" + _END + r")")
_DAY_TOKEN = (
    r"([1-9]|[12]\d|3[01]|[一二三]?十[一二三四五六七八九]?|[一二三四五六七八九])\s*(?:日|号"
    + _END
    + r")"
)
# 仅在已有完整日期时检查省略年月的其他日，避免把并列日期截断成单日。
_ADDITIONAL_DAY = re.compile(_LEFT + _DAY_TOKEN)
_ONLY = re.compile(
    r"(?:^|[，。！？、,;；:：.!?（(]|查|查询|看|统计|截至|从|至|到|在|是|按|改为|那|月|月的)\s*"
    + _DAY_TOKEN
)
_NUMBER = _LEFT + r"(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月(?!奶)"
_MONTH = re.compile(_NUMBER + "|" + _LEFT + r"(\d{4})[-/](\d{1,2})(?![\d/-])")
_MONTH_ONLY = re.compile(
    r"\s*(?:那(?:么)?\s*)?(?:先?只(?:查|看)\s*)?"
    + _NUMBER
    + r"(?:份)?\s*(?:呢|[，,]\s*(?:继续|仍然)?用刚才的口径)?[？?。.!！\s]*"
)
_REL_MONTH = re.compile(r"上上(?:个)?月|[上本这下前](?:个)?月")
_DELTA = {
    "大前天": -3,
    "前天": -2,
    "day before yesterday": -2,
    "the day before yesterday": -2,
    "two days ago": -2,
    "昨天": -1,
    "昨日": -1,
    "yesterday": -1,
    "今天": 0,
    "今日": 0,
    "today": 0,
    "明天": 1,
    "明日": 1,
    "tomorrow": 1,
    "后天": 2,
}
_REL = re.compile(
    r"大前天|前天|昨[天日]|今[天日]|明[天日]|后天|\b(?:(?:the\s+)?day before yesterday|"
    r"two days ago|yesterday|today|tomorrow)\b|[上本这](?:周|星期)[一二三四五六日天]",
    re.I,
)
_BOUND = re.compile(
    r"不查|不要|排除|不含|不包括|[以之][前后]|以外|之外|示例|例如|比如|\b(?:not|except|excluding|before|after)\b",
    re.I,
)
_PERIOD = re.compile(r"截至|同比|环比|比较|对比|相比|\b(?:since|until|through)\b", re.I)
_COMPARE = re.compile(r"分别|比较|对比|相比|相差|差额|差了|涨跌|涨幅|跌幅|多了|少了|环比|基准")
_DAILY = re.compile(r"每天|每日|逐日|按天|按日|走势|趋势|折线")
_TOTAL = re.compile(r"合计|汇总|累计|总共|一共|总计|总[额量数]")
_OTHER = re.compile(
    r"[上下这本]周|[上下这]个星期|[前去今本]年|[上下这本]季|[月年][初末]|月底|季度|[零一二两三四五六七八九十百\d]+\s*(?:天|周|年)|\b(?:last|next|this|past)\s+(?:\d+\s+)?(?:days?|weeks?|months?|years?)\b",
    re.I,
)


def date_only_question(text: str) -> bool:
    """只改变统计日期的短问才允许沿用已执行窗口的年份和业务条件。"""
    value = re.sub(r"^\s*(?:那(?:么)?|改(?:查|为)|换成)?\s*", "", text)
    value = re.sub(r"\s*(?:的呢|呢)?[？?。.!！\s]*$", "", value)
    return bool(_EXACT.fullmatch(value) or _PARTIAL_DAY.fullmatch(value))


def partial_days(text: str) -> list[re.Match]:
    """排除已经包含在完整年月日中的局部匹配。"""
    exact = list(_EXACT.finditer(text))
    return [
        part
        for part in _PARTIAL_DAY.finditer(text)
        if not any(full.start() <= part.start() < full.end() for full in exact)
    ]


def month_offset(value: date, offset: int) -> date:
    """以月序号平移，跨年时不继承日号。"""
    year, index = divmod(value.year * 12 + value.month - 1 + offset, 12)
    return date(year, index + 1, 1)


def full_day(match: re.Match) -> date:
    """日期无效直接拒绝，不能由数据库隐式转换。"""
    year, month, day = (
        (match[1], match[3], match[4]) if match[1] else (match[5], match[6], match[7])
    )
    return date(int(year), int(month), int(day))


def relative_day(text: str, anchor: date) -> date:
    """按自然周周一计算相对星期。"""
    key = " ".join(text.lower().split())
    if key in _DELTA:
        return anchor + timedelta(days=_DELTA[key])
    day = min(6, "一二三四五六日天".index(text[-1]))
    return anchor + timedelta(days=day - anchor.weekday() - (7 if text.startswith("上") else 0))


def compare_months(text: str, months: list[re.Match], anchor: date) -> tuple[date, date] | None:
    """确定比较方向。没有明确基准时按自然先后，不能随意丢弃第三个月。"""
    year = anchor.year
    points = set()
    for ref in months:
        explicit = ref[1] or ref[3]
        number = int(ref[2] or ref[4])
        if not explicit and any(point.month == number for point in points):
            continue
        year = int(explicit or year)
        points.add(date(year, number, 1))
    if len(points) > 2:
        raise ValueError("比较范围超过两个月")
    if len(points) != 2:
        return None
    chosen = re.search(r"(?:以|按)\s*" + _NUMBER + r"\s*(?:为|作为)?\s*(?:基准|基期|基数)", text)
    versus = re.search(_NUMBER + r"\s*(?:比|相比|相较于)\s*" + _NUMBER, text)
    base = min(points)
    if chosen or versus:
        raw, number = (chosen[1], chosen[2]) if chosen else (versus[3], versus[4])
        matches = [d for d in points if d.month == int(number) and (not raw or d.year == int(raw))]
        if len(matches) != 1:
            raise ValueError("基准月份不唯一")
        base = matches[0]
    return base, next(d for d in points if d != base)


def completes_month(question: str, answer: str) -> bool:
    """只能用完整年月或相对月份补齐唯一日号，不能吞掉其它新增条件。"""
    if _EXACT.search(question) or _MONTH.search(question) or _REL_MONTH.search(question):
        return False
    days = list(_ONLY.finditer(question))
    supplied = answer.strip().rstrip("。！？!?")
    month = _MONTH.fullmatch(supplied)
    return (
        len(days) == 1
        and days[0][1].isdigit()
        and bool((month and (month[1] or month[3])) or _REL_MONTH.fullmatch(supplied))
    )


def time_role(text: str | None) -> bool:
    """独立时间轴不能再次被当作维度或全量对象。"""
    return bool(text and _DAILY.fullmatch(text))


def calendar_literal(text: str, value: str) -> bool:
    """已从同一原话识别的完整日期或日号不重复绑定为普通订单、对象等筛选。"""
    if not value or _BOUND.search(_REL.sub("", text)):
        return False
    # 仅承认完整的相对日期，不能把复合日期中的局部词当作单独条件。
    if any(match[0] == value for pattern in (_REL, _REL_MONTH) for match in pattern.finditer(text)):
        return True

    def normal(part: str) -> str:
        """只忽略构成日历表达的空白。"""
        return "".join(part.split())

    # 纯年月是时间范围而非业务成员。只处理唯一的完整年月，不能截短具体日期。
    months = list(_MONTH.finditer(text))
    if len(months) == 1 and not _EXACT.search(text) and not _ONLY.search(text):
        ref = months[0]
        year = ref[1] or ref[3]
        month = int(ref[2] or ref[4])
        if (
            year
            and 1 <= month <= 12
            and (
                normal(value) in (normal(ref[0]), f"{year}-{month:02d}")
                or (_MONTH_ONLY.fullmatch(value) and ref[0] in value)
            )
        ):
            return True
    for match in _EXACT.finditer(text):
        try:
            if normal(value) in (normal(match[0]), full_day(match).isoformat()):
                return True
        except ValueError:
            return False
    # 完整月日原词即使缺年份，也不能作为其他业务筛选。
    if any(normal(value) == normal(part[0]) for part in partial_days(text)):
        return True
    return any(
        normal(value) == normal(day[0][day.start(1) - day.start() :])
        for day in _ONLY.finditer(text)
    )


def temporal_only(text: str, token: str) -> bool:
    """
    只有每一处都已归入日历或日期轴的原词，才不再作为独立计量单位。
    """
    if not token or token not in text:
        return False
    remaining = text
    for matcher in (_TAIL, _EXACT, _PARTIAL_DAY, _DAILY, _REL_MONTH, _MONTH, _REL):
        # 单独要求的单位、名称或其它上下文必须留在原句里。
        remaining = matcher.sub(" ", remaining)
    return token not in remaining


def has_date(text: str) -> bool:
    """只有用户给出了时间证据，才允许模型绑定未被日历解析的日期。"""
    return any(
        pattern.search(text) for pattern in (_EXACT, _ONLY, _MONTH, _REL_MONTH, _REL, _OTHER)
    )


def parse(job: CalendarInput, anchor: date) -> CalendarScope:
    """按原话证据裁决时间，不根据用户行业或字段名猜测。"""
    combined = job.question + ("\n补充：" + job.supplement if job.supplement else "")
    text = job.supplement if job.supplement and has_date(job.supplement) else combined
    # 完整年月补充只能补齐原来唯一的月日，不能将其解释为新的整月。
    year = job.reference_year
    clarified_month = None
    original_days = partial_days(job.question)
    if (
        job.supplement
        and len(original_days) == 1
        and (supplied := _MONTH.fullmatch(job.supplement.strip().rstrip("。！？!?")))
    ):
        explicit = supplied[1] or supplied[3]
        clarified_month = int(supplied[2] or supplied[4])
        text = job.question
        if explicit:
            year = int(explicit)
    exact = list(_EXACT.finditer(text))
    partial = partial_days(text)
    relative = list(_REL.finditer(text))
    months = list(_MONTH.finditer(text))
    shifts = list(_REL_MONTH.finditer(text))
    only = list(_ONLY.finditer(text))
    original = _MONTH_ONLY.fullmatch(job.question)
    restated = bool(
        original
        and job.supplement
        and len(months) == 1
        and months[0][1]
        and (not original[1] or original[1] == months[0][1])
        and int(original[2]) == int(months[0][2])
    )
    scope = CalendarScope(
        anchor=anchor,
        kind="MODEL" if has_date(text) else "NONE",
        daily=bool(_DAILY.search(combined)),
        total=bool(_TOTAL.search(combined)),
        restated=restated,
    )
    # 只消除来自独立度量限定的边界词，不能吞掉日期本身的限制。
    qualifier = job.qualifier
    check = text
    if qualifier and len(qualifier) > 2 and text.count(qualifier) == 1 and not has_date(qualifier):
        start = text.index(qualifier)
        if any(
            (start > m.end() and text[m.end() : start].strip())
            or (
                m.start() > start + len(qualifier)
                and text[start + len(qualifier) : m.start()].strip()
            )
            for m in months + shifts
        ):
            check = text.replace(qualifier, "", 1)
    # 相对日期是一个整体，内部的 before 不能再次解释为日期边界。
    if _BOUND.search(_REL.sub("", check)):
        return scope
    if partial:
        # 日期的年份只来自原话、明确补充或同一已执行历史，不允许模型截取月份。
        if (
            exact
            or relative
            or shifts
            or len(partial) != 1
            or len(months) != 1
            or _PERIOD.search(text)
        ):
            return scope
        part = partial[0]
        tail = _TAIL.match(text, part.end())
        if _ADDITIONAL_DAY.search(text[tail.end() if tail else part.end() :]):
            return scope
        if not year:
            return scope.model_copy(update={"needsMonth": True})
        point = date(year, clarified_month or int(part[1]), int(part[2]))
        if tail:
            return scope.model_copy(
                update={"kind": "RANGE", "start": point, "end": point.replace(day=int(tail[1]))}
            )
        return scope.model_copy(update={"kind": "DAY", "start": point, "end": point})
    if len(exact) == 2 and not relative:
        first, last = exact
        if re.fullmatch(r"\s*(?:到|至|—|–|~|～)\s*", text[first.end() : last.start()]):
            return scope.model_copy(
                update={"kind": "RANGE", "start": full_day(first), "end": full_day(last)}
            )
        return scope
    if len(exact) == 1 and not relative:
        point = full_day(exact[0])
        tail = _TAIL.match(text, exact[0].end())
        if _ADDITIONAL_DAY.search(text[: exact[0].start()]) or _ADDITIONAL_DAY.search(
            text[tail.end() if tail else exact[0].end() :]
        ):
            return scope
        if tail:
            return scope.model_copy(
                update={"kind": "RANGE", "start": point, "end": point.replace(day=int(tail[1]))}
            )
        if not _PERIOD.search(text) and not shifts and len(months) <= 1:
            return scope.model_copy(update={"kind": "DAY", "start": point, "end": point})
        return scope
    if exact:
        return scope
    if (
        len(months) >= 2
        and _COMPARE.search(text)
        and not scope.daily
        and not shifts
        and not relative
        and not only
    ):
        comparison = compare_months(text, months, anchor)
        if comparison:
            return scope.model_copy(
                update={"kind": "COMPARE", "start": comparison[0], "end": comparison[1]}
            )
    if _PERIOD.search(text):
        return scope
    if len(relative) == 1 and not (months or only or shifts):
        point = relative_day(relative[0][0], anchor)
        return scope.model_copy(update={"kind": "DAY", "start": point, "end": point})
    if relative:
        return scope
    if job.supplement and completes_month(job.question, job.supplement) and not only:
        # 补全原日号时只替换缺少的年月，不把上一完整日期混入新月份。
        only = list(_ONLY.finditer(job.question))
    if only and not (shifts or months):
        return scope.model_copy(update={"needsMonth": True})
    if len(shifts) + len(months) != 1:
        return scope
    if shifts:
        offset = {"上上月": -2, "上月": -1, "本月": 0, "这月": 0, "下月": 1}.get(
            shifts[0][0].replace("个", "")
        )
        if offset is None:
            return scope
        point = month_offset(anchor, offset)
    else:
        ref = months[0]
        if not (ref[1] or ref[3]):
            return scope
        point = date(int(ref[1] or ref[3]), int(ref[2] or ref[4]), 1)
    if only:
        if len(only) != 1 or not only[0][1].isdigit():
            return scope
        point = point.replace(day=int(only[0][1]))
        return scope.model_copy(update={"kind": "DAY", "start": point, "end": point})
    return scope.model_copy(
        update={"kind": "MONTH", "start": point, "end": month_offset(point, 1) - timedelta(days=1)}
    )


async def calendar_scope(job: CalendarInput) -> CalendarScope:
    """固定接受时刻与业务时区；越界和无效日期不参与规划。"""
    anchor = job.anchor.astimezone(ZoneInfo("Asia/Shanghai")).date()
    try:
        result = parse(job, anchor)
        if result.kind == "RANGE" and result.start > result.end:
            raise ValueError("区间倒序")
        return result
    except (ValueError, OverflowError):
        return CalendarScope(anchor=anchor, kind="INVALID")
