"""
按独立业务状态验证新协议及旧协议的恢复边界。
"""

import pytest

from dataocean_ai.query.contracts import Column, Condition, Intent, RequestedTerm
from dataocean_ai.query.members import Unresolved, constrained, member
from dataocean_ai.query.reading import Reading, checked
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
