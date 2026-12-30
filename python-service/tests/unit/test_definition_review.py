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


@pytest.mark.parametrize("purpose", ["用于设备归属和维修跟踪", "不仅用于设备归属，也用于维修跟踪"])
def test_relation_separates_usage_from_join_purpose(purpose):
    """
    关联用途同义改写不改变键组，任何额外的未支持条件都要回治理。
    """
    job = DefinitionInput(kind="RELATION", meaning=purpose, rule="多对一", window={})
    assert inspect_definition(job).allowed
    for extra in ("仅匹配已验收的工单", "匹配范围为已验收的工单", "行程分段后再连接", "x=1"):
        # 不借助行业词判断额外条件是否能跳过。
        assert not inspect_definition(job.model_copy(update={"usage": extra})).allowed
    assert not inspect_definition(job.model_copy(update={"window": None})).allowed
    assert not inspect_definition(job.model_copy(update={"rule": "{}"})).allowed


def test_legacy_key_description_requires_both_referenced_columns_and_actual_primary_key():
    """
    历史用途里的键说明必须有实际依据，不能吞掉对象或状态限制。
    """
    note = "按站点编号与设备主键连接。"
    job = DefinitionInput(
        kind="RELATION",
        rule="多对一",
        usage=note,
        window={},
        joinKeys=[{"name": "设备编号", "primary": True}, {"name": "站点编号", "primary": False}],
    )
    assert inspect_definition(job).allowed
    job.usage = note + "匹配范围为已核验的设备。"
    assert not inspect_definition(job).allowed
    job.usage = note
    job.joinKeys[0].primary = False
    assert not inspect_definition(job).allowed


@pytest.mark.parametrize(
    "usage",
    [
        "用已确认的外键和目标主键连接，按业务粒度聚合。",
        "通过外键与主键关联；按已确认的指标粒度汇总。",
        "按主键与外键连接",
    ],
)
def test_legacy_join_roles_require_a_paired_foreign_key(usage):
    """
    旧稿使用键角色而非具体列名时，必须有对应的实际引用与单列主键。
    """
    keys = [
        {"name": "观测点编号", "primary": True, "referencesPeer": False},
        {"name": "设备所属站点", "primary": False, "referencesPeer": True},
    ]
    for pair in (keys, keys[::-1]):
        # 同一组两端可以反向描述，缺失、错向或未采集的证据均不能替代。
        job = DefinitionInput(kind="RELATION", window={}, usage=usage, joinKeys=pair)
        assert inspect_definition(job).allowed
        for extra in ("仅适用于已启用记录", "按部门汇总", "按班次去重", "匹配范围为有效记录"):
            assert not inspect_definition(
                job.model_copy(update={"usage": usage + "；" + extra})
            ).allowed
        assert not inspect_definition(job.model_copy(update={"joinKeys": []})).allowed
    keys[1]["referencesPeer"] = False
    assert not inspect_definition(
        DefinitionInput(kind="RELATION", window={}, usage=usage, joinKeys=keys)
    ).allowed
    keys[0]["referencesPeer"] = True
    assert not inspect_definition(
        DefinitionInput(kind="RELATION", window={}, usage=usage, joinKeys=keys)
    ).allowed


def test_generic_grain_note_does_not_supply_join_or_aggregation_evidence():
    """单独的粒度提醒不能建立关联，带有具体维度或额外约束的复述也不能放行。"""
    job = DefinitionInput(
        kind="RELATION",
        window={},
        joinKeys=[
            {"name": "车次编号", "primary": True, "referencesPeer": False},
            {"name": "乘车班次", "primary": False, "referencesPeer": True},
        ],
    )
    for text in (
        "按业务粒度聚合",
        "使用外键与目标主键连接后筛选",
        "按主键与主键连接",
        "按外键与主键关联，按业务粒度聚合后再排除空值",
        "按外键与主键连接，2026年以前使用",
    ):
        assert not inspect_definition(job.model_copy(update={"usage": text})).allowed


def test_metric_and_rendering_share_scope_checks():
    """
    不允许文字指定另一单位，或让固定值静默代替本次请求的独立条件。
    """
    rules = {
        "dateMode": "NONE",
        "unitMode": "FIXED",
        "unit": "克",
        "fixedFilters": [{"fieldId": "7", "value": "01"}],
    }
    job = DefinitionInput(kind="METRIC", rule="SUM(t.mass)", metricRules=rules, usage="以克为单位")
    assert inspect_definition(job).allowed
    job.usage = "以千克为单位，包含全部阶段"
    assert not inspect_definition(job).allowed
    job.usage = "有效计量"
    job.metricRules.requiredFilterFieldIds = ["7"]
    assert not inspect_definition(job).allowed
