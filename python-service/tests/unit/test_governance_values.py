"""
只允许具有对应主体的声明支持缺失值、空字符串和数值零的含义。
"""

import pytest

from dataocean_ai.governance.table_description import grounded_field


@pytest.mark.parametrize(
    ("key", "quote", "text", "allowed"),
    [
        ("zeroMeaning", "数据异常，不得改写为零。", "空值视为数据异常，不得改写为零。", False),
        ("emptyMeaning", "数据异常", "空值视为数据异常。", False),
        ("nullMeaning", "数据异常", "空值视为数据异常。", True),
        ("zeroMeaning", "实测为零", "零值表示实测为零。空值表示缺失。", True),
        ("zeroMeaning", "有效", "零值不表示有效。", False),
        ("zeroMeaning", "未填写", "空字符串表示未填写；0 表示已核实。", False),
        ("nullMeaning", "有效", "NULL 表示未填写。0 表示有效。", False),
        ("emptyMeaning", "未填写", "空字符串表示未填写；0 表示已核实。", True),
        ("zeroMeaning", "无读数", "0 表示无读数。", True),
        ("zeroMeaning", "无读数", "10 表示无读数。", False),
        ("nullMeaning", "未上报", "NULL：未上报。", True),
        ("nullMeaning", "未上报", "仅在暂停期间，空值表示未上报。", False),
        ("nullMeaning", "未上报", "仅在暂停期间：空值表示未上报。", False),
        ("zeroMeaning", "未借出", "反例：零表示未借出。", False),
        ("nullMeaning", "缺失", "零表示未登记，空值表示缺失，仅适用于旧记录。", False),
        ("meaning", "借阅次数，NULL 表示未借阅", "NULL 表示未记录。", False),
        ("unit", "件", "按物品编号去重计数，单位件。", False),
        ("unit", "升", "每行一条记录，按时间升序。", False),
        ("unit", "克", "计量单位是千克。", False),
        ("unit", "千克", "计量单位是千克。", True),
        ("unit", "mW", "Unit: MW", False),
        ("unit", "MW", "Unit: MW", True),
        ("unit", "kWh", "读数单位为 kWh，汇总单位为 MWh。", True),
        ("unit", "MWh", "读数单位为 kWh，汇总单位为 MWh。", False),
        ("unit", "件", "无单位。每件单独登记。", False),
        ("unit", "kg", "禁止标记为单位 kg。", False),
        ("unit", "L", "Do not use unit: L", False),
        ("unit", "kg", "不使用换算值。计量单位为 kg。", True),
    ],
)
def test_missing_value_roles_require_distinct_evidence(key, quote, text, allowed):
    """
    相同字面量出现在同段不同主语、否定或长编码中时，不可作为另一种值的证据。
    """
    assert grounded_field(key, quote, [text], {"type": "int"}) is allowed
