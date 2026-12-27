"""
问数前的受限输出意图与交付后的序列计算。两个纯函数均不调用供应商或写入检查点。
"""

import re
import unicodedata
from datetime import date
from decimal import ROUND_HALF_UP, Decimal, InvalidOperation, localcontext
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field

from dataocean_ai.core.text import utf16_units
from dataocean_ai.query.contracts import Check


class RequestReview(BaseModel):
    """
    只接收平台当前生效的输出限制标识，规则识别失败不放行。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)
    # 经过身份校验的原话及同轮补答。
    question: str = Field(min_length=1, max_length=1210)
    # 稳定列级限制由平台按真实投影核对。
    policies: list[Literal["PROCUREMENT", "CUSTOMER_PHONE"]] = Field(min_length=1, max_length=2)


# 迁移既有访问控制的输入检查，规则仅拦截直接披露，不能据此选择度量或授权字段。
_RESTRICTED = {
    "PROCUREMENT": re.compile(
        r"采购.{0,8}(成本|单价|价格|进价|金额)|进货.{0,8}(成本|单价|价格|金额)|进价|"
        r"(purchase|procurement|supplier|unit|product)[_ .-]*(cost|price)|(^|[^a-z])cost([^a-z]|$)",
        re.I,
    ),
    "CUSTOMER_PHONE": re.compile(
        r"联系(?:电话|手机|号码)|客户(?:的)?(?:电话|手机号|手机号码|座机)|(?:电话|手机|座机)号(?:码)?|座机"
        r"|(?<![a-z])(?:phone|mobile|telephone|tel)(?![a-z])",
        re.I,
    ),
}
_CONDITION = re.compile(r"(?:作为|用于|按|以).{0,20}(?:条件|筛选|过滤)|不(?:返回|展示|显示)", re.S)


def review_request(job: RequestReview) -> Check:
    """
    只有明确要求披露时才提前拒绝。通过后还有独立的投影、输出和实际数据检查。
    """
    text = unicodedata.normalize("NFKC", job.question).strip()
    words = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", text)
    blocked = any(
        _RESTRICTED[code].search(words) or _RESTRICTED[code].search(text) for code in job.policies
    )
    if "CUSTOMER_PHONE" in job.policies and text == "电话":
        blocked = True
    return Check(decision="DENY" if blocked and not _CONDITION.search(text) else "ALLOW")


class SeriesInput(BaseModel):
    """
    仅接收平台批准的双列时间序列。原始明细、连接信息和模型凭据不进入本协议。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)
    # 来自受控投影的日期列名。
    kind: Literal["date", "comparison_month"]
    # 已核验窗口的首尾，比较时按基础月、目标月排序。
    start: str = Field(max_length=10)
    # 实际统计区间的结束业务日。
    end: str = Field(max_length=10)
    # 快照中的指标名、单位及有界的日期数值对。
    label: str = Field(min_length=1, max_length=512)
    # 数值使用的计量单位。
    unit: str | None = Field(default=None, max_length=256)
    # 受控投影返回的逐行日期和数值。
    rows: list[list[str | None]] = Field(max_length=2000)


class SeriesSummary(BaseModel):
    """
    不适用时保留空值，不能推测缺失月份或把空值补成零。
    """

    model_config = ConfigDict(extra="forbid")
    # 仅限这些事实生成的确定性说明。
    text: str | None = Field(default=None, max_length=1000)


def number(raw: str) -> Decimal:
    """
    限制有效位数和指数，避免异常数字放大正文或产生非有限比较。
    """
    if len(raw) > 128:
        raise ValueError
    value = Decimal(raw)
    if not value.is_finite() or abs(value.as_tuple().exponent) > 256:
        raise ValueError
    return value


def compare(job: SeriesInput, unit: str) -> str | None:
    """
    使用已验证基准顺序，以十进制定点计算差额和变动率。
    """
    if len(job.rows) != 2:
        return None
    (base, a), (target, b) = job.rows
    if base != job.start or target != job.end or base == target:
        return None
    for month in (base, target):
        # 限定实际 SQL 产生的完整月份标签。
        if date.fromisoformat(month + "-01").isoformat()[:7] != month:
            return None
    # 空月份不会跳过另一个实测值的完整性检查，禁止将未经核实的文本拼入说明。
    before = number(a) if a is not None else None
    after = number(b) if b is not None else None
    left = "暂无数据" if a is None else a + unit
    right = "暂无数据" if b is None else b + unit
    amounts = f"{base} 的{job.label}为 {left}，{target} 为 {right}。"
    if before is None or after is None:
        return amounts + "有月份缺少数据，无法计算差额和涨跌幅。"
    with localcontext() as ctx:
        # 输入有效位与指数均有上限，差额和除法不得按默认精度提前舍入。
        ctx.prec = 1024
        delta = after - before
        direction = "减少" if delta < 0 else "增加" if delta > 0 else "持平，差额为"
        detail = f"以 {base} 为基准，{target} {direction} {abs(delta):f}{unit}。"
        if before == 0:
            return amounts + detail + "基准月为零，涨跌幅无法计算。"
        percent = (delta * 100 / before).quantize(Decimal("0.0001"), rounding=ROUND_HALF_UP)
        rate = "按负数基期原值计算的涨跌幅为 " if before < 0 else "涨跌幅为 "
        return (
            amounts
            + detail
            + rate
            + ("+" if percent > 0 else "")
            + f"{percent if percent else abs(percent):f}%。"
        )


def extrema(job: SeriesInput, unit: str) -> str | None:
    """
    保留原始显示精度。日期缺测只影响覆盖说明，不补入极值。
    """
    start, end = date.fromisoformat(job.start), date.fromisoformat(job.end)
    if start >= end:
        return None
    days = set()
    points = []
    for label, raw in job.rows:
        if not label:
            return None
        day = date.fromisoformat(label)
        if day.isoformat() != label or not start <= day <= end or day in days:
            return None
        days.add(day)
        if raw is not None:
            points.append((number(raw), raw, label))
    if not points:
        return None

    def display(point):
        """
        并列日期只列前三项并报告总数。
        """
        matches = sorted(d for amount, _, d in points if amount == point[0])
        rendered = "、".join(matches[:3])
        if len(matches) > 3:
            rendered += f" 等 {len(matches)} 天"
        return f"{point[1]}{unit}（{rendered}）"

    low = min(points, key=lambda p: p[0])
    high = max(points, key=lambda p: p[0])
    prefix = (
        ("有数据的日期中，" if len(points) < (end - start).days + 1 else "") + "单日" + job.label
    )
    if low[0] == high[0]:
        return prefix + "最低和最高均为 " + display(low) + "。"
    return prefix + "最低为 " + display(low) + "，最高为 " + display(high) + "。"


def summarize(job: SeriesInput) -> SeriesSummary:
    """
    对标签冲突、非数值、超长或旧快照格式不生成计算说明。
    """
    if any(len(row) != 2 for row in job.rows):
        return SeriesSummary()
    unit = " " + job.unit if job.unit and job.unit.strip() else ""
    try:
        text = compare(job, unit) if job.kind == "comparison_month" else extrema(job, unit)
    except (ValueError, InvalidOperation, OverflowError):
        return SeriesSummary()
    return SeriesSummary(text=text if text and utf16_units(text) <= 1000 else None)
