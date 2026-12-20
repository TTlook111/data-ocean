"""
验证展示只来自已经完整捕获的双列快照，时间顺序和数字边界均不可放宽。
"""

import pytest

from dataocean_ai.query.delivery import RequestReview, SeriesInput, review_request, summarize


@pytest.mark.parametrize(
    "rows",
    [
        [],
        [["2024-01", "1"]],
        [["2024-01", "1", "2"]],
        [["2024-02", "1"], ["2024-01", "2"]],
        [["2024-01", "1" * 129], ["2024-02", "0"]],
        [["2024-01", "1e999"], ["2024-02", "1"]],
        [["2024-01", "text"], ["2024-02", None]],
    ],
)
def test_month_comparison_rejects_untrusted_values(rows):
    """
    异常值、过长数字、缺月及错位的月份均不能生成有效摘要。
    """
    data = SeriesInput(
        kind="comparison_month", start="2024-01", end="2024-02", label="净值", rows=rows
    )
    assert summarize(data).text is None


def test_date_rows_are_bounded_and_ties_are_stable():
    """
    缺测保持空白。并列日期排序后只列前三项，不能把空值当零。
    """
    days = ["2024-03-0" + str(i) for i in range(1, 6)]
    data = SeriesInput(
        kind="date",
        start=days[0],
        end=days[-1],
        label="产量",
        rows=[[k, "1.50"] for k in reversed(days)],
    )
    assert (
        summarize(data).text
        == "单日产量最低和最高均为 1.50（2024-03-01、2024-03-02、2024-03-03 等 5 天）。"
    )
    for rows in ([[None, "1"]], [[days[0], None]], [["2024-03-06", "2"]], [["2024-02-31", "2"]]):
        # 未知日期和无有效值的序列不提供统计结论。
        assert summarize(data.model_copy(update={"rows": rows})).text is None
    assert summarize(data.model_copy(update={"end": days[0]})).text is None


def test_sensitive_field_precheck_normalizes_tokens():
    """
    原始字段名、全角输入和驼峰字段名受到相同规则约束。
    """
    for raw in ("电话", "customerPhone", "ｐｈｏｎｅ"):
        # 明确披露必须在读取任何资料之前被阻止。
        assert (
            review_request(RequestReview(question=raw, policies=["CUSTOMER_PHONE"])).decision
            == "DENY"
        )
