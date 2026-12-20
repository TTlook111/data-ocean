"""日期归一覆盖原有用法、跨年、闰日和无效区间。"""

import asyncio
from datetime import date

import pytest

from dataocean_ai.query.calendar_scope import CalendarInput, calendar_scope


def resolve(question, supplement=None, qualifier=None, anchor="2026-11-21T16:10:00Z"):
    """固定时钟，使用 UTC 与业务日不同的接受时间。"""
    return asyncio.run(
        calendar_scope(
            CalendarInput(
                anchor=anchor, question=question, supplement=supplement, qualifier=qualifier
            )
        )
    )


@pytest.mark.parametrize(
    ("question", "start", "end", "kind"),
    [
        ("昨天的合计", "2026-11-21", "2026-11-21", "DAY"),
        ("the day before yesterday", "2026-11-20", "2026-11-20", "DAY"),
        ("上周五", "2026-11-13", "2026-11-13", "DAY"),
        ("2026 年 11 月，按金额从高到低", "2026-11-01", "2026-11-30", "MONTH"),
        ("2026年11月17日至20日逐日", "2026-11-17", "2026-11-20", "RANGE"),
        ("2024-02-27 到 2024-02-29", "2024-02-27", "2024-02-29", "RANGE"),
        ("2026/11/19", "2026-11-19", "2026-11-19", "DAY"),
        ("10 月比 11 月少了多少钱？", "2026-11-01", "2026-10-01", "COMPARE"),
        ("2026年10月和11月分别是多少？以10月为基准", "2026-10-01", "2026-11-01", "COMPARE"),
        ("对比 2025年12月和2026年1月，以12月为基准。", "2025-12-01", "2026-01-01", "COMPARE"),
    ],
)
def test_windows(question, start, end, kind):
    """日历范围和比较方向不受午夜、排序或业务名称影响。"""
    result = resolve(question)
    assert result.anchor == date(2026, 11, 22)
    assert (str(result.start), str(result.end), result.kind) == (start, end, kind)


@pytest.mark.parametrize(
    "question", ["2026-02-29", "2026年11月22日到20日", "2026-10-30到32日", "2026年13月"]
)
def test_invalid(question):
    """无效日期不能变成默认当天。"""
    assert resolve(question).kind == "INVALID"


def test_reference_and_clarification():
    """仅独立补充的日期能覆盖前一个，复合描述保留模型核对。"""
    assert resolve("20号的库存").needsMonth
    assert resolve("20号的库存", "这个月").start == date(2026, 11, 20)
    assert resolve("查2026-11-18", "改查昨天").start == date(2026, 11, 21)
    assert resolve("那10月呢", "2026 年 10 月的运费").restated
    assert not resolve("那10月呢", "2026 年 11 月的运费").restated
    assert resolve("上个月", "", anchor="2026-01-02T00:00:00Z").start == date(2025, 12, 1)
    assert resolve("设备 12 号机组").kind == "NONE"
    assert resolve("排除2026-11-19").kind == "MODEL"
    assert resolve("校准之前的能耗，2026年11月", qualifier="校准之前").kind == "MONTH"
    assert resolve("2026年11月之前的能耗", qualifier="月之前").kind == "MODEL"
    assert resolve("查SKU-2026-11-19").kind == "NONE"


def test_month_completes_exact_day_only():
    """不能把补充年份和月份解释为整月。完整日期的明确变更独立处理。"""
    assert str(resolve("29号的读数", "2024年2月").start) == "2024-02-29"
    assert resolve("29号的读数", "2025年2月").kind == "INVALID"
    assert resolve("2026年10月20日的读数", "2026年11月").kind == "MONTH"


def test_full_day_stays_atomic_when_followed_by_a_dimension():
    """
    完整的业务日期不能丢失日号，单独的设备编号仍不解释为日期。
    """
    assert resolve("2024年2月29号机房用电").start == date(2024, 2, 29)
    assert resolve("2023年2月29号机房用电").kind == "INVALID"
    assert resolve("设备 29 号机房").kind == "NONE"
    assert (
        resolve("2024年2月，记录按设备分组，同一设备不要合并", qualifier="同一设备不要合并").kind
        == "MONTH"
    )
    assert resolve("不要查2024年2月，按设备分组", qualifier="按设备分组").kind == "MODEL"


def test_partial_date_never_collapses_into_month():
    """
    具体日号可以等待年份，也可以用明确补充的年月恢复为单日。
    """
    unclear = resolve("那3月12日呢？")
    assert unclear.kind == "MODEL" and unclear.needsMonth
    assert resolve("3月12日的工时", "2025年3月").start == date(2025, 3, 12)
    assert resolve("3月12日的工时", "2025年4月").start == date(2025, 4, 12)
    assert resolve("2月29日的工时", "2025年2月").kind == "INVALID"
    assert resolve("3月12日的工时", "4月").needsMonth
    assert resolve("3月12日、3月13日的工时").kind == "MODEL"
    assert resolve("3月12日和13日的工时").kind == "MODEL"
    assert resolve("3月12日至15日的工时", "2025年3月").end == date(2025, 3, 15)


def test_calendar_axis_does_not_consume_an_explicit_unit():
    """
    日期后缀和时间轴不等于独立的单位要求。
    """
    from dataocean_ai.query.calendar_scope import temporal_only

    assert temporal_only("2025年2月3日到6日逐日展示", "日")
    assert not temporal_only("2025年2月3日到6日的工时单位为日", "日")


@pytest.mark.parametrize(
    "text,kind",
    [
        ("比较2026年1月、2月、3月", "INVALID"),
        ("比较2026年1月和1月", "MODEL"),
        ("比较2025年1月与2026年1月，以1月为基准", "INVALID"),
        ("2026-01-02和2026-02-03", "MODEL"),
        ("2026-01-02到2026-02-03", "RANGE"),
        ("今天和昨天", "MODEL"),
        ("2026-01-02与昨天", "MODEL"),
        ("2026年3月5日和6日", "MODEL"),
        ("2026年3月5日至7日、9日", "MODEL"),
        ("2026年3月5日设备12号机组", "DAY"),
        ("2026年1月、2月", "MODEL"),
    ],
)
def test_distinct_time_roles_never_flatten_multiple_dates(text, kind):
    """
    不能把多月比较、单日清单或相对时间冲突压缩成任意单日。
    """
    assert resolve(text).kind == kind


def test_calendar_values_require_exact_proof():
    """
    日历冲突、空字面值和无效日期均不能移除条件。
    """
    from dataocean_ai.query.calendar_scope import calendar_literal

    assert not calendar_literal("不要查询2026年9月", "2026年9月")
    assert not calendar_literal("2026年2月29日", "2026-02-29")
    assert not calendar_literal("2026年9月", "")
    assert not calendar_literal("大前天", "前天")
    assert not calendar_literal("排除昨天", "昨天")
    assert calendar_literal("the day before yesterday", "the day before yesterday")
    assert calendar_literal("2026年9月份数据", "2026年9月份")
    assert calendar_literal("那11月21日呢？", "11月21日")
