"""
独立评测不把未提交、误拒或派发后失败当成已经交付的错数。
"""

import pytest
from query_pairs import compare, engine_coverage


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


def test_engine_receipts_must_prove_actual_route():
    """没有调用旧模型不能直接证明执行了引擎，检查点也必须存在。"""
    cases = {
        "r": {"request": "1", "state": "RESULT_DELIVERED", "sent": True},
        "q": {"state": "BLOCKED"},
        "p": {"request": "2", "state": "PERMISSION_DENIED"},
    }
    receipt = {
        "id": "1",
        "steps": "engine,engine-member",
        "nodes": "intent",
        "ver": 7,
        "gen": 0,
    }
    refused = {"id": "2", "steps": "intent", "nodes": "intent", "ver": 7, "gen": 0}
    result = engine_coverage(cases, [receipt, refused])
    assert result["engine"] == result["member"] == ["r"]
    assert (
        result["before_engine"] == ["p"]
        and result["blocked"] == ["q"]
        and not result["legacy"]
    )
    for change in (
        {"nodes": "intent,sql-generate"},
        {"steps": "engine,bind"},
        {"gen": 23},
        {"ver": 6},
    ):
        assert engine_coverage(cases, [receipt | change, refused])["legacy"] == ["r"]
    with pytest.raises(ValueError):
        engine_coverage(cases, [receipt | {"steps": ""}, refused])
    with pytest.raises(ValueError):
        engine_coverage(cases, [receipt, receipt])
