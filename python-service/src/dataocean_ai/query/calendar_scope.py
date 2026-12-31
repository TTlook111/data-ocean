"""
将用户的时间表达相对于请求接受时刻归一。未知复合范围留给受约束的规划。
"""

import re
from datetime import date, timedelta
from typing import Literal, Self
from zoneinfo import ZoneInfo

from pydantic import (
    AwareDatetime,
    BaseModel,
    ConfigDict,
    Field,
    SerializerFunctionWrapHandler,
    model_serializer,
    model_validator,
)


class CalendarInput(BaseModel):
    """
    时间解析只能使用冻结时钟和本轮两段原话。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 本轮日历换算使用的带时区基准时刻。
    anchor: AwareDatetime
    # 用户原始问题，保留日期片段。
    question: str = Field(min_length=1, max_length=600, repr=False)
    # 当前澄清轮收到的时间补答。
    supplement: str | None = Field(default=None, max_length=600, repr=False)
    # 已核实的业务限定语，防止误作日期条件。
    qualifier: str | None = Field(default=None, max_length=120, repr=False)
    # 仅日期回指时使用已执行窗口唯一确定的年份。
    reference_year: int | None = Field(default=None, ge=1, le=9999)


class TimeIntent(BaseModel):
    """
    记录原话中彼此独立的时间片段和所要求的交付关系。
    """

    model_config = ConfigDict(extra="forbid")
    # 连续区间保留完整原词，不将起止日拆成两个查询窗口。
    windows: list[str] = Field(min_length=1)
    # 多窗口的交付关系不明确时保留待确认状态。
    output: Literal["SINGLE", "SEPARATE", "COMBINED", "MONTH_COMPARE", "UNCONFIRMED"]


class CalendarScope(BaseModel):
    """
    返回闭区间；按月比较的两个日期分别表示基准月和目标月的首日。
    """

    model_config = ConfigDict(extra="forbid")
    # 计算相对日期的基准日。
    anchor: date
    # 当前能确定的日期范围类型。
    kind: Literal["NONE", "MODEL", "DAY", "RANGE", "MONTH", "COMPARE", "INVALID"] = "NONE"
    # 范围起始日或比较的基准月首日。
    start: date | None = None
    # 范围截止日或比较的目标月首日。
    end: date | None = None
    # 是否逐日交付结果。
    daily: bool = False
    # 是否要求整个区间的汇总值。
    total: bool = False
    # 是否仍需补充日号对应的月份。
    needsMonth: bool = False  # noqa: N815
    # 本轮是否重新给出了日期信息。
    restated: bool = False
    # 旧回执未记录原话片段，续作时由 Python 核对其完整性。
    timeIntent: TimeIntent | None = None  # noqa: N815

    @property
    def multiple_windows(self) -> bool:
        """
        只有已核实的两月比较能交付多窗口，其他窗口属于当前能力缺口。
        """
        return bool(self.timeIntent and len(self.timeIntent.windows) > 1 and self.kind != "COMPARE")

    @model_validator(mode="after")
    def check_intent(self) -> Self:
        """
        时间片段与已核实范围之间的业务一致性在 Python 内核验。
        """
        if self.timeIntent is not None:
            # 旧回执允许缺少时间证据，新回执的范围与交付关系必须一致。
            count = len(self.timeIntent.windows)
            output = self.timeIntent.output
            if (
                (output == "SINGLE") != (count == 1)
                or (output == "MONTH_COMPARE") != (self.kind == "COMPARE")
                or count > 1
                and self.kind not in ("MODEL", "COMPARE")
            ):
                raise ValueError("时间意图与范围不一致")
        return self

    @model_serializer(mode="wrap")
    def keep_shape(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        保留旧回执的字段形状，避免改变已冻结的恢复输入。
        """
        result = handler(self)
        if self.timeIntent is None:
            # 未记录时间片段的历史回执不增加空字段。
            result.pop("timeIntent", None)
        return result


# 日期只依据词法边界识别，不能把编号的一部分解释成日期。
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
_RANGE_DAY = r"\s*(?:至|到|—|–|~|～)\s*(\d{1,2})\s*"
_TAIL = re.compile(_RANGE_DAY + r"(?:日|号" + _END + r")")
# 仅当完整月日已定位且有明确区间连接符时，允许简写结束日后直接承接文字。
_CONTEXT_TAIL = re.compile(_RANGE_DAY + r"号(?![A-Za-z0-9_/-]|\.\d)")
# 年份可以作为单一月日或连续区间的紧邻括注，不能跨业务词借用其他年份。
_YEAR_NOTE = re.compile(r"\s*(?:这[两一二三四五六七八九十几\d]+天)?\s*[（(]\s*(\d{4})\s*年\s*[）)]")
_DAY_NUMBER = r"([1-9]|[12]\d|3[01]|[一二三]?十[一二三四五六七八九]?|[一二三四五六七八九])\s*"
_DAY_TOKEN = _DAY_NUMBER + r"(?:日|号" + _END + r")"
# 仅在已有完整日期时检查省略年月的其他日，避免把并列日期截断成单日。
_ADDITIONAL_DAY = re.compile(_LEFT + _DAY_TOKEN)
_ONLY_PREFIX = (
    r"(?:^|[，。！？、,;；:：.!?（(]|查|查询|看|统计|截至|从|至|到|在|是|按|改为|那|月|月的)\s*"
)
_ONLY = re.compile(_ONLY_PREFIX + _DAY_TOKEN)
# 前置简写日号缺少常规结束边界时，仍须有日期角色和随后相邻的已识别时间证据。
_LEADING_DAY = re.compile(_ONLY_PREFIX + _DAY_NUMBER + r"号(?![A-Za-z0-9_/-]|\.\d)")
_NUMBER = _LEFT + r"(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月"
_MONTH = re.compile(_NUMBER + "|" + _LEFT + r"(\d{4})[-/](\d{1,2})(?![\d/-])")
_MONTH_ONLY = re.compile(
    r"\s*(?:那(?:么)?\s*)?(?:先?只(?:查|看)\s*|(?:只|仅)?(?:把|将)?月份(?:调到|改到|改为|换成)\s*)?"
    + _NUMBER
    + r"(?:份)?\s*(?:呢|[，,]\s*(?:(?:继续|仍然)?用刚才的口径|"
    + r"(?:保留|沿用)(?:刚才|上轮|上次)的(?:分组和)?(?:算法|口径|计算方式)))?[？?。.!！\s]*"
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
# 只有带时间定位的其他周期可成为独立窗口。裸时长和分组单位留给业务意图核对。
_ANCHORED_PERIOD = re.compile(
    r"[上下这本]周|[上下这]个星期|[前去今本]年|[上下这本]季(?:度)?|[月年][初末]|月底"
    r"|(?:最近|过去|未来|近|接下来)\s*[零一二两三四五六七八九十百\d]+\s*(?:天|周|个月|年)"
    r"|\b(?:last|next|this|past)\s+(?:\d+\s+)?(?:days?|weeks?|months?|years?)\b",
    re.I,
)
_OTHER = re.compile(
    _ANCHORED_PERIOD.pattern + r"|季度|[零一二两三四五六七八九十百\d]+\s*(?:天|周|年)", re.I
)
_RANGE_LINK = re.compile(r"\s*(?:到|至|—|–|~|～)\s*")
# 日期序列中承接前后时间的简写日号有明确的日期角色，业务编号仍按原有词法判断。
_DAY_LIST_LINK = re.compile(r"\s*(?:[、，,；;和与或]|(?:以|并)?及|还有)\s*")
_COMBINE_WINDOWS = re.compile(r"合并(?:统计|计算|汇总)|一起(?:统计|计算|汇总)|合在一起")


def range_tail(text: str, end: int) -> re.Match | None:
    """
    已定位月日之后的明确区间终点可以使用简写日号，不能因后续文字而丢失终点。
    """
    return _TAIL.match(text, end) or _CONTEXT_TAIL.match(text, end)


def time_intent(text: str) -> TimeIntent | None:
    """
    先完整收集独立时间证据，再允许日历将每个窗口换算为日期。
    """
    spans: list[tuple[int, int]] = []
    matches = [
        (match.start(), match.end())
        for pattern in (_EXACT, _PARTIAL_DAY, _MONTH, _REL, _REL_MONTH, _ANCHORED_PERIOD)
        for match in pattern.finditer(text)
    ]
    # 日号需有独立日期上下文。设备编号等裸「号」不能仅凭词形新增时间窗口。
    matches.extend((match.start(1), match.end()) for match in _ONLY.finditer(text))
    for pattern in (_EXACT, _PARTIAL_DAY):
        # 明确的简写结束日属于当前区间，保留原文，包括使用「号」的日号。
        for match in pattern.finditer(text):
            if tail := range_tail(text, match.end()):
                matches.append((tail.start(1), tail.end()))
    for match in reversed(list(_LEADING_DAY.finditer(text))):
        # 只在前置日号具有日期角色且与后续时间相连时承认该窗口，不扩展设备编号。
        if any(
            match.end() <= start and _DAY_LIST_LINK.fullmatch(text[match.end() : start])
            for start, _ in matches
        ):
            matches.append((match.start(1), match.end()))
    for match in _ADDITIONAL_DAY.finditer(text):
        # 除已经明确定位的区间日号，允许日期序列中的简写日号承接相邻时间原词。
        if match[0].endswith("日") or any(
            (end <= match.start() and _DAY_LIST_LINK.fullmatch(text[end : match.start()]))
            or (match.end() <= start and _DAY_LIST_LINK.fullmatch(text[match.end() : start]))
            for start, end in matches
        ):
            matches.append((match.start(), match.end()))
    for start, end in sorted(matches):
        # 完整年月日内部的年月、日号及年份都属于同一原话证据。
        if spans and start < spans[-1][1]:
            previous_start, previous_end = spans[-1]
            spans[-1] = (previous_start, max(previous_end, end))
        elif (
            spans
            and not text[spans[-1][1] : start].strip()
            and text[spans[-1][0] : spans[-1][1]].endswith("年")
            and _MONTH.fullmatch(text[start:end])
        ):
            # 相邻的年份与月份构成同一个月份表达。
            spans[-1] = (spans[-1][0], end)
        else:
            spans.append((start, end))
    windows = []
    index = 0
    while index < len(spans):
        # 只合并明确相连的两个端点。其余日期均保留为独立窗口。
        start, end = spans[index]
        if index + 1 < len(spans) and _RANGE_LINK.fullmatch(text[end : spans[index + 1][0]]):
            index += 1
            end = spans[index][1]
        windows.append(text[start:end])
        index += 1
    if not windows:
        return None
    output = (
        "SINGLE"
        if len(windows) == 1
        else "SEPARATE"
        if _COMPARE.search(text)
        else "COMBINED"
        if _COMBINE_WINDOWS.search(text)
        else "UNCONFIRMED"
    )
    return TimeIntent(windows=windows, output=output)


# 单独改日号必须明示其它条件不变，不能把对象编号或独立问题解释成历史日期。
DAY_SWITCH = re.compile(
    r"\s*(?:改到|换到|改成|换成|改为)\s*(\d{1,2})\s*[日号]\s*[，,]\s*"
    r"(?:其他|其余|别的|剩下的)条件(?:不变|照旧|一样|沿用)[。？！?!\s]*"
)


def date_only_question(text: str) -> bool:
    """
    只改变统计日期的短问才允许沿用已执行窗口的年份和业务条件。
    """
    value = re.sub(
        r"^\s*(?:那(?:么)?|回到|(?:把日期)?(?:改查|改为|改成|换成|换到|改到))?\s*", "", text
    )
    # 只允许重申原口径，不吞掉新的业务对象、排序或额外筛选。
    value = re.sub(r"[，,]\s*(?:仍然?|继续)按原口径(?:查|查询|统计)[。？！?!\s]*$", "", value)
    value = re.sub(r"\s*(?:的呢|呢)?[？?。.!！\s]*$", "", value)
    return bool(
        _EXACT.fullmatch(value) or _PARTIAL_DAY.fullmatch(value) or DAY_SWITCH.fullmatch(text)
    )


def partial_days(text: str) -> list[re.Match]:
    """
    排除已经包含在完整年月日中的局部匹配。
    """
    exact = list(_EXACT.finditer(text))
    return [
        part
        for part in _PARTIAL_DAY.finditer(text)
        if not any(full.start() <= part.start() < full.end() for full in exact)
    ]


def month_offset(value: date, offset: int) -> date:
    """
    以月序号平移，跨年时不继承日号。
    """
    year, index = divmod(value.year * 12 + value.month - 1 + offset, 12)
    return date(year, index + 1, 1)


def full_day(match: re.Match) -> date:
    """
    日期无效直接拒绝，不能由数据库隐式转换。
    """
    year, month, day = (
        (match[1], match[3], match[4]) if match[1] else (match[5], match[6], match[7])
    )
    return date(int(year), int(month), int(day))


def relative_day(text: str, anchor: date) -> date:
    """
    按自然周周一计算相对星期。
    """
    key = " ".join(text.lower().split())
    if key in _DELTA:
        return anchor + timedelta(days=_DELTA[key])
    day = min(6, "一二三四五六日天".index(text[-1]))
    return anchor + timedelta(days=day - anchor.weekday() - (7 if text.startswith("上") else 0))


def compare_months(text: str, months: list[re.Match], anchor: date) -> tuple[date, date] | None:
    """
    确定比较方向。没有明确基准时按自然先后，不能随意丢弃第三个月。
    """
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
    """
    仅识别补齐单一日期或同月连续区间的答复，含其他条件时仍须理解用户的编辑。
    """
    if _EXACT.search(question) or _REL_MONTH.search(question) or _REL.search(question):
        return False
    supplied = answer.strip().rstrip("。！？!?")
    month = _MONTH.fullmatch(supplied)
    complete = bool(month and (month[1] or month[3]))
    if _MONTH.search(question):
        # 原问已有月日、仅缺年份时，与日历解析使用相同的月日和区间边界。
        # 纯年月不是另一个业务成员，不能作为替换条件进入筛选绑定。
        dates = partial_days(question)
        if not complete or len(dates) != 1 or len(_MONTH.findall(question)) != 1:
            return False
        day = dates[0]
        tail = range_tail(question, day.end())
        return not (
            _ADDITIONAL_DAY.search(question[: day.start()])
            or _ADDITIONAL_DAY.search(question[tail.end() if tail else day.end() :])
            or _PERIOD.search(question)
            or _BOUND.search(question)
        )
    days = list(_ONLY.finditer(question))
    return (
        len(days) == 1
        and days[0][1].isdigit()
        and (complete or bool(_REL_MONTH.fullmatch(supplied)))
    )


def time_role(text: str | None) -> bool:
    """
    独立时间轴不能再次被当作维度或全量对象。
    """
    return bool(text and _DAILY.fullmatch(text))


def daily_subject(statement: str, expression: str) -> str | None:
    """
    只定位与计量短语紧邻的逐日主体，日期窗口、展示指令及其他分句不充当主体。
    """
    if not expression or statement.count(expression) != 1:
        # 不能跨多处同名表达确定筛选的作用域。
        return None
    start = statement.index(expression)
    candidates = []
    for match in _DAILY.finditer(statement):
        # 只接受紧挨已核实计量动作的日粒度，不把句末趋势、图表或排序要求当作边界。
        if match[0] not in ("每天", "每日", "逐日") or not (
            start <= match.start() and match.end() < start + len(expression) or match.end() == start
        ):
            continue
        head = re.split(r"[，,。？！!?；;\n]", statement[: match.start()])[-1].strip()
        # 提问引导语不属于具体名称。按某时间列列出结果是展示要求。
        head = re.sub(r"^(?:请问|请帮我|请)?(?:查询|查看|统计|查一下|查)?\s*", "", head)
        if re.fullmatch(r"按.+(?:列出|展示|显示|查看|统计)", head):
            continue
        if head and not has_date(head):
            # 不从日期、并列词或长名称内部猜测一个短名称。
            candidates.append(head)
    return candidates[0] if len(candidates) == 1 else None


def annotated_date(text: str) -> str | None:
    """
    把紧邻单独月日或同月区间的括注年份还原到句首。其他文字和附加条件一律不改写。
    """
    part = _PARTIAL_DAY.match(text)
    if not part:
        # 不解析夹在业务标识或否定条件中的日期片段。
        return None
    tail = range_tail(text, part.end())
    end = tail.end() if tail else part.end()
    note = _YEAR_NOTE.fullmatch(text, end)
    return f"{note[1]}年{text[:end]}" if note else None


def repeats_comparison_period(value: str, calendar: CalendarScope) -> bool:
    """
    完整双月或其中一个独立月份已经由日历确认，不把同一段时间重复编译成记录筛选。
    """
    if calendar.kind != "COMPARE" or not calendar.start or not calendar.end:
        # 未确认的时间范围不授权消除任何条件。
        return False
    parts = re.split(r"\s*(?:和|与|及|、)\s*", value.strip())
    if len(parts) == 1:
        # 单个回声必须与唯一完整时间片段一致。拒绝从日期、跨年同月或业务编号截取月份。
        windows = calendar.timeIntent.windows if calendar.timeIntent else []
        if windows.count(value) != 1:
            return False
    elif len(parts) != 2:
        # 不移除带额外业务限定、比较基准或第三个月的词组。
        return False
    expected = {calendar.start, calendar.end}
    for part in parts:
        # 每个原词都要唯一对应一个本轮年月，同月跨年时不从顺序猜年份。
        match = _MONTH.fullmatch(part)
        if not match:
            return False
        year, month = match[1] or match[3], int(match[2] or match[4])
        found = {
            day for day in expected if day.month == month and (not year or day.year == int(year))
        }
        if len(found) != 1:
            return False
        expected -= found
    # 每个片段都已对应唯一月份，双月表达还必须覆盖两个不同的比较端点。
    return len(parts) == 1 or not expected


def calendar_literal(text: str, value: str) -> bool:
    """
    已从同一原话识别的完整日期或日号不再重复绑定为普通字段筛选。
    """
    if not value or _BOUND.search(_REL.sub("", text)):
        return False
    # 仅承认完整的相对日期，不能把复合日期中的局部词当作单独条件。
    if any(match[0] == value for pattern in (_REL, _REL_MONTH) for match in pattern.finditer(text)):
        return True

    def normal(part: str) -> str:
        """
        只忽略构成日历表达的空白。
        """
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
    submitted = _EXACT.fullmatch(value.strip())
    for match in _EXACT.finditer(text):
        try:
            # 完整年月日先校验自然日，再比较同义后缀和补零。无效日期不能凭字面相同通过。
            if submitted and full_day(match) == full_day(submitted):
                return True
        except ValueError:
            return False
    # 完整月日原词即使缺年份，也不能作为其他业务筛选。
    if any(normal(value) == normal(part[0]) for part in partial_days(text)):
        return True
    # 只有完整日期和年份能对齐时才识别为同一时间条件。
    annotated = annotated_date(re.split("[，,]", text, maxsplit=1)[0].strip())
    if annotated and normal(value) == normal(annotated):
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
    """
    只有用户给出了时间证据，才允许模型绑定未被日历解析的日期。
    """
    return any(
        pattern.search(text) for pattern in (_EXACT, _ONLY, _MONTH, _REL_MONTH, _REL, _OTHER)
    )


def parse(job: CalendarInput, anchor: date) -> CalendarScope:
    """
    按原话证据裁决时间，不根据用户行业或字段名猜测。
    """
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
        timeIntent=time_intent(text),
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
    if scope.multiple_windows:
        # 完整月比较是当前唯一可表达的多窗口。所有片段都须属于该比较。
        if (
            len(months) >= 2
            and _COMPARE.search(text)
            and not scope.daily
            and all(_MONTH.fullmatch(window) for window in scope.timeIntent.windows)
        ):
            comparison = compare_months(text, months, anchor)
            if comparison:
                # 两个月及原文中重述的基准月全部纳入同一比较回执。
                return scope.model_copy(
                    update={
                        "kind": "COMPARE",
                        "start": comparison[0],
                        "end": comparison[1],
                        "timeIntent": scope.timeIntent.model_copy(
                            update={"output": "MONTH_COMPARE"}
                        ),
                    }
                )
        # 独立窗口尚未形成可执行时间范围，不能让局部日期分支提前结束。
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
        tail = range_tail(text, part.end())
        rest = text[tail.end() if tail else part.end() :]
        if _ADDITIONAL_DAY.search(rest):
            return scope
        if note := _YEAR_NOTE.match(rest):
            # 多个年份或与已补充年月冲突时不能擅自选其一。
            if len(re.findall(r"(?<!\d)\d{4}\s*年", combined)) != 1:
                return scope.model_copy(update={"needsMonth": True})
            year = int(note[1])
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
        tail = range_tail(text, exact[0].end())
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
    """
    固定接受时刻与业务时区；越界和无效日期不参与规划。
    """
    anchor = job.anchor.astimezone(ZoneInfo("Asia/Shanghai")).date()
    try:
        original = time_intent(job.question) if job.supplement else None
        if original and len(original.windows) > 1:
            # 原问的多个窗口不能被后续无关的日期补充值静默覆盖。
            unresolved = parse(job.model_copy(update={"supplement": None}), anchor)
            if unresolved.multiple_windows:
                return unresolved
        result = parse(job, anchor)
        if result.kind == "RANGE" and result.start > result.end:
            raise ValueError("区间倒序")
        return result
    except (ValueError, OverflowError):
        return CalendarScope(anchor=anchor, kind="INVALID")
