"""
跨端治理准入验证，不依赖任何行业源或模型调用。
"""

import pytest

from dataocean_ai.governance.definition import (
    ContentInput,
    DefinitionInput,
    check_content,
    inspect_definition,
)


@pytest.mark.parametrize(
    "text,allowed",
    [
        ("自 2026-11-25 开始生效（含当日）", True),
        ("自 2026-11-26 开始生效（含当日）", False),
        ("此关系仅适用于 2026-11-25 起的已付款订单。", False),
        ("2026 年 11 月 25 日以后才能用于区域归属。", False),
        ("２０２６年１１月２５日以后才能用于区域归属。", False),
        ("二〇二六年十一月二十五日以后的归属记录。", False),
        ("此关系仅适用于已支付订单", False),
        ("按采集主键连接批次和仪表", True),
        ("状态 = 'OK'", False),
    ],
)
def test_relation_note_can_only_repeat_a_confirmed_endpoint(text, allowed):
    """
    不能以自由文本扩展结构化日期窗口。
    """
    job = DefinitionInput(window={"validFrom": "2026-11-25"}, usage=text)
    assert inspect_definition(job).allowed is allowed


def test_literal_is_not_a_technical_reference():
    """
    去除字符串字面量的同时保留限定名的顺序和大小写。
    """
    result = inspect_definition(
        DefinitionInput(rule="SUM(T.qty * source.T.unit)", meaning="T.qty 与 'a.b'")
    )
    assert result.references == ["T.qty", "source.T.unit"]
    assert not result.allowed


@pytest.mark.parametrize(
    "value,missing",
    [
        ({"meaning": "是否已核销维修金额"}, []),
        ({"meaning": "是否已核销维修金额", "unitRequirement": "OPTIONAL"}, []),
        ({"meaning": "仪表读数", "unitRequirement": "REQUIRED"}, ["unit"]),
        ({"meaning": "仪表读数", "unitRequirement": "REQUIRED", "unit": "按计量单位列记录"}, []),
        ({"meaning": "状态"}, ["valueDescription"]),
        ({"meaning": "状态", "valueMappings": [{"code": "1", "meaning": "开"}]}, []),
        ({"meaning": "待确认"}, ["meaning"]),
    ],
)
def test_column_requirements(value, missing):
    """
    字段是否缺少必要说明由同一治理节点判断。
    """
    assert (
        check_content(ContentInput(column=True, content=value, nativeType="int")).missing == missing
    )


def test_table_grain_and_business_time_are_independent():
    """
    时区声明只用于完整性检查，JVM 另验 IANA 标识。
    """
    assert check_content(ContentInput(column=False, content={})).missing == ["purpose", "rowGrain"]
    sample = ContentInput(column=True, nativeType="timestamp", content={"meaning": "记录日期"})
    assert check_content(sample).missing == ["timeSemantics", "businessTimeZone"]
    sample.content.update(timeSemantics="本地无时区")
    assert check_content(sample).missing == []


@pytest.mark.parametrize(
    ("role", "native", "extra", "missing"),
    [
        ("IDENTIFIER", "varchar", {"meaning": "设备编码"}, []),
        ("CATEGORY", "varchar", {}, ["valueDescription"]),
        ("MEASURE", "decimal", {}, ["unit"]),
        ("MEASURE", "int", {"unitRequirement": "OPTIONAL"}, []),
        ("TIME", "date", {}, ["timeSemantics"]),
        ("TIME", "timestamp", {"timeSemantics": "并非无时区字段"}, ["businessTimeZone"]),
        ("TIME", "timestamp", {"timeSemantics": "登记时刻", "timeZoneMode": "LOCAL"}, []),
        (
            "TIME",
            "date",
            {"timeSemantics": "业务日", "timeZoneMode": "LOCAL", "businessTimeZone": "UTC"},
            ["timeZoneMode"],
        ),
    ],
)
def test_role_drives_content_requirements(role, native, extra, missing):
    """
    人工角色、时区方式与现有类型检查共同决定真实缺项。
    """
    content = {"fieldRole": role, "meaning": "监测值", **extra}
    assert (
        check_content(ContentInput(column=True, nativeType=native, content=content)).missing
        == missing
    )
