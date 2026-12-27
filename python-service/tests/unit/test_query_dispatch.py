"""
跨阶段调度只请求有依据的下一项工具。
"""

import asyncio

import pytest
from pydantic import ValidationError

from dataocean_ai.query.dispatch import Observation, next_action


@pytest.mark.parametrize(
    ("stage", "facts", "expected"),
    [
        ("OPEN", ["EARLIER"], "SUMMARY"),
        ("HISTORY", ["FIXED"], "RECALL"),
        ("OPEN", [], "UNDERSTAND"),
        ("INTENT", ["MEMBERS_MISSING"], "WAIT"),
        ("INTENT", ["MEMBERS_MISSING", "VALUE_CANDIDATE"], "RECALL"),
        ("HITS", ["RERANK_AVAILABLE"], "USE_HITS"),
        ("HITS", ["MULTIPLE", "RERANK_AVAILABLE"], "RERANK"),
        ("EVIDENCE", ["INHERIT"], "REUSE"),
        ("EVIDENCE", ["AMBIGUOUS"], "WAIT"),
        ("EVIDENCE", [], "PLAN"),
        ("INVALID", ["REPAIR_AVAILABLE"], "STOP"),
        ("INVALID", ["PARAMETER_MISMATCH", "REPAIR_AVAILABLE"], "REPAIR"),
        ("REVIEW_ERROR", [], "STOP"),
        ("REVIEW_ERROR", ["FORMAT_CONFIRMED"], "RETRY_REVIEW"),
        ("COMPILED", ["OUTPUT_REQUIRED"], "DUAL_REVIEW"),
        ("COMPILED", [], "REVIEW"),
    ],
)
def test_routing(stage, facts, expected):
    """
    工具结果决定下一步，未知结果不得借修正路径重发。
    """
    job = Observation(version=3, stage=stage, facts=facts)
    assert asyncio.run(next_action(job)).model_dump() == {"stage": stage, "action": expected}


def test_no_execution_action():
    """
    不能通过观察内容注入命令。
    """
    with pytest.raises(ValidationError):
        Observation(version=3, stage="OPEN", facts=["EXECUTE"])
