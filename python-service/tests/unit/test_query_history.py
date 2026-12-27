"""
本人同源回指及日期变更的独立验证。
"""

import asyncio

import pytest

from dataocean_ai.query.history import (
    HistoryInput,
    ReferenceInput,
    resolve_history,
    select_reference,
)


def resolve(question, year="2025", clause=None, supplement=None, reply="NONE"):
    """
    以已授权的历史范围作为唯一可用的原计划。
    """
    previous = (
        None
        if not year
        else {
            "requestId": "one",
            "question": "设备运行时间",
            "metric": "运行时间",
            "filtered": True,
            "time": {
                "field": {"table": "log", "column": "day"},
                "mode": "RANGE",
                "start": year + "-12-01",
                "end": "2026-01-20",
            },
        }
    )
    return asyncio.run(
        resolve_history(
            HistoryInput(
                question=question,
                prior=previous,
                calendar={"anchor": "2026-11-22"},
                referenceClause=clause,
                supplement=supplement,
                reply=reply,
            )
        )
    )


@pytest.mark.parametrize(
    ("text", "kind", "offset"),
    [
        ("那前一天呢？", "ADJACENT", -1),
        ("后1天", "ADJACENT", 1),
        ("上一天的总耗用多少", "NEW", None),
        ("上周呢", "WEEK", None),
        ("那10月呢", "ASK_MONTH", None),
        ("那12月呢", "MONTH", None),
        ("那11月的退款呢？", "NEW", None),
        ("日期不变，换设备", "KEEP_DATE", None),
        ("其他条件不变", "KEEP_SCOPE", None),
    ],
)
def test_continuation(text, kind, offset):
    """
    仅明确的承接可以绕过本轮重规划。
    """
    result = resolve(text)
    assert (result.kind, result.offset) == (kind, offset)
    assert result.previousId == "one"


def test_context_boundary():
    """
    缺历史或跨年不明时禁止套用系统年份。
    """
    assert resolve("那十月呢？", None).previousId is None
    assert resolve("11月", None).kind == "ASK_MONTH"
    assert resolve("11月", "2026").start.isoformat() == "2026-11-01"
    assert resolve("同一设备，12月呢？", clause="同一设备").start.isoformat() == "2025-12-01"
    assert resolve("不查同一设备，12月呢？", clause="同一设备").kind == "NEW"
    week = resolve("上周呢")
    assert (str(week.start), str(week.end)) == ("2026-11-09", "2026-11-15")
    assert resolve("那东厂呢").shortValue == "东厂"
    assert resolve("那东厂呢", None).shortValue is None
    assert resolve("前一天", supplement="发运日", reply="ADJACENT").offset == -1
    assert resolve("前一天", supplement="2026-11-03", reply="ADJACENT").offset is None


def test_only_one_positive_matching_filter():
    """
    回指同名歧义、排除和不存在的字段时只允许澄清。
    """

    def choose(*fields):
        """
        按已核验的原物理字段序号选择。
        """
        return asyncio.run(select_reference(ReferenceInput(dimension="设备", fields=fields))).index

    first = {"index": 0, "names": ["设备名称"], "excluded": False}
    assert choose(first) == 0
    assert choose(first | {"excluded": True}) is None
    assert choose(first, first | {"index": 1}) is None
    assert choose(first | {"names": ["设备组"]}) is None
