"""
按独立业务状态验证新协议及旧协议的恢复边界。
"""

from datetime import date

import pytest

from dataocean_ai.query.calendar_scope import CalendarScope
from dataocean_ai.query.contracts import (
    Changes,
    Column,
    Condition,
    Intent,
    RequestedTerm,
    TimeSelection,
)
from dataocean_ai.query.members import Unresolved, constrained, member
from dataocean_ai.query.reading import Reading, checked
from dataocean_ai.query.state import merge, window
from dataocean_ai.query.terms import Evidence


def test_read_demand():
    """
    同一问题保留原文依据，不能把计量与展示混合。
    """
    r = Reading(
        kind="NEW",
        metric="载重",
        changes={"period": "UNSET", "output": "VALUE", "grain": "DAY", "unit": "吨"},
    )
    intent = checked(r, "逐日载重多少吨", [])
    assert intent.changes.grain == "DAY"
    assert intent.changes.unit == "吨"
    assert "changes" not in Intent(retrievalQuery="原有问题").model_dump()
    with pytest.raises(ValueError):
        # 用户没有提到的度量不得进入状态。
        checked(r, "逐日收入是多少", [])


def test_controlled_domain():
    """
    消除有据的冗余排除，不接受未知编码或与固定口径矛盾的状态。
    """
    field = Column(table="movement", column="state")
    domain = [{"code": "A", "meaning": "有效"}, {"code": "X", "meaning": "取消"}]
    fact = {"kind": "COLUMN", "id": "3", "label": "movement.state", "mappings": domain}
    proof = Evidence(snippet={"semantic": {"concepts": [fact]}}, fields={"3": field}, dates=[])
    fixed = [Condition(field=field, value="A")]
    term = RequestedTerm(phrase="不要取消", value="取消", mode="EXCLUDE")
    assert constrained(member([proof], [], fixed, term), fixed)
    with pytest.raises(Unresolved):
        # 取消与有效互斥。
        constrained(member([proof], [], fixed, term.model_copy(update={"mode": "INCLUDE"})), fixed)
    with pytest.raises(Unresolved):
        # 未确认编码不进入计划。
        member([proof], [field], [], RequestedTerm(phrase="暂停", value="暂停", mode="INCLUDE"))


def test_independent_grain_and_edit():
    """
    已确认范围和成员只能由各自操作修改。
    """
    field = Column(table="meter", column="day")
    prior = TimeSelection(field=field, mode="RANGE", start="2026-03-01", end="2026-03-03")
    change = Changes(grain="DAY", period="SAME", output="VALUE")
    clock = CalendarScope(anchor=date(2026, 5, 1))
    daily = window(change, field, clock, prior)
    assert (daily.start, daily.end, daily.mode) == ("2026-03-01", "2026-03-03", "TREND")
    with pytest.raises(Unresolved):
        # 上文丢失不能默认成当天。
        window(change, field, clock, None)
    a = Condition(field=Column(table="meter", column="site"), value="甲")
    b = a.model_copy(update={"value": "乙"})
    assert merge([a], [(None, a)]) == [a]
    assert merge([a], [("REPLACE", b)]) == [b]
    assert all(x.member for x in merge([a], [("APPEND", b)]))
    assert merge([a], [("REMOVE", a)]) == []
    assert prior.mode == "RANGE"
