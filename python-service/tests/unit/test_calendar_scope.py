"""
日期归一覆盖原有用法、跨年、闰日和无效区间。
"""

import asyncio
from datetime import date

import pytest
from pydantic import ValidationError

from dataocean_ai.query.calendar_scope import CalendarInput, CalendarScope, calendar_scope


def test_calendar_literal_accepts_only_the_original_range_with_annotated_year():
    """
    时间表达改写后只忽略同一时间窗，不能吞掉年份、边界或业务成员的差异。
    """
    from dataocean_ai.query.calendar_scope import calendar_literal

    question = "7月8日到10日（2025年），运费多少"
    assert calendar_literal(question, "2025年7月8日到10日")
    assert not calendar_literal(question, "2024年7月8日到10日")
    assert not calendar_literal(question, "2025年7月8日到11日")
    assert not calendar_literal(question, "2025年7月8日到10日的运费")
    assert not calendar_literal("7月8日到10日（2025年）的运费", "2025年7月8日到10日")


def resolve(question, supplement=None, qualifier=None, anchor="2026-11-21T16:10:00Z"):
    """
    固定时钟，使用 UTC 与业务日不同的接受时间。
    """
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
        ("2025年3月12日至15号运费合计", "2025-03-12", "2025-03-15", "RANGE"),
        ("3月12日至13日这两天（2025年）的运费", "2025-03-12", "2025-03-13", "RANGE"),
        ("2月29日 (2024年) 的读数", "2024-02-29", "2024-02-29", "DAY"),
        ("2024-02-27 到 2024-02-29", "2024-02-27", "2024-02-29", "RANGE"),
        ("2026/11/19", "2026-11-19", "2026-11-19", "DAY"),
        ("10 月比 11 月少了多少钱？", "2026-11-01", "2026-10-01", "COMPARE"),
        ("2026年10月和11月分别是多少？以10月为基准", "2026-10-01", "2026-11-01", "COMPARE"),
        ("对比 2025年12月和2026年1月，以12月为基准。", "2025-12-01", "2026-01-01", "COMPARE"),
    ],
)
def test_windows(question, start, end, kind):
    """
    日历范围和比较方向不受午夜、排序或业务名称影响。
    """
    result = resolve(question)
    assert result.anchor == date(2026, 11, 22)
    assert (str(result.start), str(result.end), result.kind) == (start, end, kind)


@pytest.mark.parametrize(
    "question", ["2026-02-29", "2026年11月22日到20日", "2026-10-30到32日", "2026年13月"]
)
def test_invalid(question):
    """
    无效日期不能变成默认当天。
    """
    assert resolve(question).kind == "INVALID"


def test_reference_and_clarification():
    """
    仅独立补充的日期能覆盖前一个，复合描述保留模型核对。
    """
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
    """
    不能把补充年份和月份解释为整月。完整日期的明确变更独立处理。
    """
    assert str(resolve("29号的读数", "2024年2月").start) == "2024-02-29"
    assert resolve("29号的读数", "2025年2月").kind == "INVALID"
    assert resolve("2026年10月20日的读数", "2026年11月").kind == "MONTH"


@pytest.mark.parametrize("noun", ["奶制品", "器械", "车辆"])
def test_stated_month_does_not_depend_on_following_noun(noun):
    """
    年月紧邻业务名称时，只按已给出的日期核实时间窗。
    """
    month = resolve(f"2026年9月{noun}的检测次数")
    assert month.kind == "MONTH"
    assert (month.start, month.end) == (date(2026, 9, 1), date(2026, 9, 30))


@pytest.mark.parametrize(
    "original,reply",
    [
        ("3月12日、3月13日的工时", "2025年3月"),
        ("3月12日与15日的工时", "2025年3月"),
        ("3月12日的工时", "2025年3月，只看一组"),
        ("2024年3月12日的工时", "2025年3月"),
        ("3月12日的工时", "3月"),
        ("3月12日的工时", "上个月"),
    ],
)
def test_compound_or_incomplete_reply_cannot_bypass_intent_review(original, reply):
    """
    只允许纯年月填补已定位的唯一时间窗。
    """
    from dataocean_ai.query.calendar_scope import completes_month

    assert not completes_month(original, reply)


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


@pytest.mark.parametrize(
    ("question", "windows", "output"),
    [
        (
            "分别统计2025年3月12日至15日，以及2025年4月的运费",
            ["2025年3月12日至15日", "2025年4月"],
            "SEPARATE",
        ),
        (
            "2025年4月的运费也查一下，另算2025年3月12日到15日",
            ["2025年4月", "2025年3月12日到15日"],
            "UNCONFIRMED",
        ),
        (
            "2025-03-12到2025-03-15和上个月合并统计",
            ["2025-03-12到2025-03-15", "上个月"],
            "COMBINED",
        ),
        ("2025年3月12日和15日的运费", ["2025年3月12日", "15日"], "UNCONFIRMED"),
        ("2025年3月12日和15号的运费", ["2025年3月12日", "15号"], "UNCONFIRMED"),
        ("查15号和2025年3月12日的运费", ["15号", "2025年3月12日"], "UNCONFIRMED"),
        ("分别统计15号和昨天的运费", ["15号", "昨天"], "SEPARATE"),
        (
            "分别统计2025年3月12日至15号以及2025年4月的运费",
            ["2025年3月12日至15号", "2025年4月"],
            "SEPARATE",
        ),
        ("昨天与15号的运费", ["昨天", "15号"], "UNCONFIRMED"),
        ("昨天以及15号的运费", ["昨天", "15号"], "UNCONFIRMED"),
        ("昨天、2025年4月的运费", ["昨天", "2025年4月"], "UNCONFIRMED"),
        ("比较2025年3月和4月，还有上周的运费", ["2025年3月", "4月", "上周"], "SEPARATE"),
    ],
)
def test_multiple_windows_preserve_every_time_fragment(question, windows, output):
    """
    独立日期片段不因首段可换算或提示词中未出现过的连接方式而丢失。
    """
    receipt = resolve(question)
    assert receipt.multiple_windows and receipt.kind == "MODEL"
    assert receipt.start is None and receipt.end is None
    assert receipt.timeIntent.windows == windows
    assert receipt.timeIntent.output == output


@pytest.mark.parametrize(
    "changes",
    [
        {"kind": "RANGE", "start": "2025-03-12", "end": "2025-03-15"},
        {"timeIntent": {"windows": ["昨天", "15号"], "output": "SINGLE"}},
    ],
)
def test_python_rejects_inconsistent_time_intent(changes):
    """
    由 Python 校验完整时间能力与回执关系，不能由局部日期或错误交付关系替代。
    """
    receipt = resolve("2025年3月12日至15日以及2025年4月的运费")
    with pytest.raises(ValidationError):
        CalendarScope.model_validate(receipt.model_dump(mode="json") | changes)


def test_continuous_range_and_complete_month_comparison_are_still_supported():
    """
    连续区间只登记一个窗口，两月比较保留用户指定的比较关系和基准月。
    """
    single = resolve("统计2025年3月12日至15日的运费合计")
    assert single.timeIntent.windows == ["2025年3月12日至15日"]
    assert not single.multiple_windows and single.timeIntent.output == "SINGLE"
    assert (single.start, single.end) == (date(2025, 3, 12), date(2025, 3, 15))
    comparison = resolve("2025年3月和4月分别是多少？以4月为基准")
    assert comparison.timeIntent.output == "MONTH_COMPARE" and not comparison.multiple_windows
    assert comparison.timeIntent.windows == ["2025年3月", "4月", "4月"]
    assert (comparison.start, comparison.end) == (date(2025, 4, 1), date(2025, 3, 1))


@pytest.mark.parametrize(
    "question",
    ["设备12号，统计2025年4月的工时", "统计2025年4月持续3天的异常", "2025年4月按季度汇总"],
)
def test_non_window_time_units_and_business_numbers_are_preserved(question):
    """
    设备编号、持续时长和分组单位不是独立的查询起止范围。
    """
    result = resolve(question)
    assert result.kind == "MONTH" and result.timeIntent.windows == ["2025年4月"]


def test_business_number_before_a_date_is_not_a_shorthand_window():
    """
    只有具备日期角色的裸日号才能承接相邻窗口，保留前置设备编号的业务含义。
    """
    result = resolve("查设备15号和2025年3月12日的工时")
    assert result.kind == "DAY" and result.timeIntent.windows == ["2025年3月12日"]


def test_unrelated_supplement_does_not_reduce_original_windows():
    """
    升级前等待中的补答不能将原有多个独立窗口覆盖成单日或单月。
    """
    question = "2025年3月12日至15日以及2025年4月的运费"
    original = resolve(question)
    for supplement in ("东站", "2025年4月", "昨天"):
        # 不存在多窗口选择的受支持协议时，整题仍然属于能力缺口。
        assert resolve(question, supplement).timeIntent == original.timeIntent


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
    # 比较对象是分组而非日期时，同一有效公历日的「日」「号」写法不应再成为业务筛选。
    assert calendar_literal("比较2026年9月3号各站点抵达量", "2026年09月03日")
    assert calendar_literal("比较2026年9月3日的产量", "2026年9月3号")
    assert not calendar_literal("比较2026年9月3日的产量", "2026年9月4号")
    assert not calendar_literal("不含2026年9月3号的产量", "2026年9月3日")
    assert not calendar_literal("设备X2026年9月3号", "2026年9月3日")
    assert not calendar_literal("2026年2月29号的读数", "2026年2月29日")
