"""
从原话标出有明确方向的运算关系。仅供模型理解，不能作为可执行公式或字段证据。
"""

import re

# 保留两侧原话和局部条件，不跨句拼接缺失的操作数。
_PART = r"[^，,。；;！？!?\n]+?"
_SHARE = r"(?P<scale>几成|多少成|百分之几|百分之多少)"
_TOTAL_FIRST = re.compile(rf"(?P<total>{_PART})中[，,]\s*(?P<subset>{_PART})占{_SHARE}")
_SUBSET_FIRST = re.compile(rf"(?P<subset>{_PART})占(?P<total>{_PART})(?:的)?{_SHARE}")
_DIVIDE = re.compile(
    rf"(?P<left>{_PART})(?:(?<![排剔去移])除以(?!外|[上下][^，,。；;！？?]{{0,30}}外)|÷)"
    rf"(?P<right>{_PART})(?=[，,。；;！？!?\n]|$)"
)


def calculation_hint(question: str) -> dict[str, str] | None:
    """
    指明明确的整体与子集、除法方向或并列关系。含糊的表达交给普通理解流程。
    """
    share = _TOTAL_FIRST.search(question) or _SUBSET_FIRST.search(question)
    if share:
        # 成数和百分数是同一比值的两种展示尺度，不改变分子与分母的适用范围。
        return {
            "operation": "share",
            "numerator": share["subset"].strip(),
            "denominator": share["total"].strip(),
            "display": "成" if share["scale"].endswith("成") else "%",
        }
    division = _DIVIDE.search(question)
    if division:
        # 前项除以后项。具体的粒度、去重键和单位仍须由当前发布核实。
        return {
            "operation": "division",
            "numerator": division["left"].strip(),
            "denominator": division["right"].strip(),
        }
    if "平均每" in question or "加权平均" in question:
        # 不按行业词典臆测“每”对应的记录主键。
        return {"operation": "average"}
    if re.search(r"(?:和|与|及)[^，,。；;！？?]{1,40}分别(?:是|为)?多少", question):
        # 并列的维度值可以分组，同句提到的两个量不构成比值。
        return {"operation": "parallel"}
    return None
