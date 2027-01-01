"""
独立评测不把未提交、误拒或派发后失败当成已经交付的错数。
"""

import pytest
from query_pairs import compare


def test_actual_delivery_and_conversation():
    """首次回答错误时，即使后来恢复也不能把整段对话计作全对。"""
    answer = {
        "industry": "设备",
        "type": "RESULT_DELIVERED",
        "state": "RESULT_DELIVERED",
        "sent": True,
        "ok": True,
    }
    before = {"A": answer, "B": dict(answer, prior="A"), "C": dict(answer, prior="B")}
    after = {
        "A": dict(answer, ok=False),
        "B": dict(answer, prior="A", ok=False, state="TECHNICAL_FAILURE"),
        "C": dict(answer, prior="B", ok=False, state="BLOCKED", sent=False),
    }
    result = compare(before, after)
    assert result["总计"]["wrong"] == ["A"]
    assert result["总计"]["failed_after_dispatch"] == ["B"]
    assert result["追问"]["blocked"] == ["C"]
    assert result["整段对话"]["lost"] == ["A"]
    assert compare(after, before)["整段对话"]["correct"] == 1
    after["C"] = before["C"]
    assert compare(before, after)["整段对话"]["correct"] == 0


@pytest.mark.parametrize("parent", ["C", "missing"])
def test_invalid_history(parent):
    """悬空历史和循环引用不能充当有效实验。"""
    rows = {
        "C": {
            "industry": "设备",
            "type": "RESULT_DELIVERED",
            "state": "BLOCKED",
            "ok": False,
            "prior": parent,
        }
    }
    with pytest.raises(ValueError):
        compare(rows, rows)
