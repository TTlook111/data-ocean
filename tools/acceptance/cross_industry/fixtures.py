"""
五套合成业务事实。仅供验收工具建库和独立计算，产品服务不得引用本模块。
"""

import datetime as dt
import sqlite3
from dataclasses import dataclass


@dataclass(frozen=True)
class Domain:
    """
    记录合成行业的真实字段身份和可对照的业务定义。
    """

    # 独立领域代号，供报告分组。
    key: str
    # 领域中文名。
    sector: str
    # 业务库中实际表名。
    table: str
    # 本表一行的含义。
    grain: str
    # 业务日期列和业务名。
    date: tuple[str, str]
    # 已核准参与计算的状态字段、编码与含义。
    flag: tuple[str, str, str]
    # 未纳入计算的反例编码和含义。
    rejected: tuple[str, str]
    # 区域列和三个区域的正式编码。
    area: tuple[str, str, str, str]
    # 分类列、业务名和类别。
    category: tuple[str, str, str, str, str]
    # 度量列、可查询指标和计量单位。
    amount: tuple[str, str, str]
    # 去重列、计数指标和计数单位。
    identity: tuple[str, str, str]


# 同一个地区名分别对应不同的编码，不能把跨来源词义直接当作通用参数。
REGIONS = ("北区", "南区", "西区")
DOMAINS = (
    Domain(
        "R",
        "电商零售",
        "payment_entry",
        "一笔收退款明细，退款以负数记录",
        ("paid_on", "交易业务日"),
        ("posting", "P", "已记账"),
        ("U", "未记账"),
        ("market", "NR", "SR", "WR"),
        ("category", "商品类别", "文具", "厨具", "服装"),
        ("net_amount", "净实收", "元"),
        ("order_no", "成交订单数", "笔"),
    ),
    Domain(
        "I",
        "仓储库存",
        "stock_snapshot",
        "一个货位在当日结束时的结存快照",
        ("as_of_day", "盘点业务日"),
        ("audit_state", "OK", "已复核"),
        ("RAW", "待复核"),
        ("warehouse_area", "B-4", "B-2", "B-7"),
        ("zone_type", "库区类型", "冷藏", "常温", "冷冻"),
        ("free_boxes", "可售库存", "箱"),
        ("sku_code", "在库品种数", "种"),
    ),
    Domain(
        "E",
        "能耗管理",
        "power_sample",
        "电表在一个计量时段内的增量读数",
        ("meter_day", "计量业务日"),
        ("quality", "V", "校验合格"),
        ("X", "异常读数"),
        ("supply_area", "007", "008", "009"),
        ("usage_type", "用能类型", "照明", "制冷", "动力"),
        ("consumption", "用电量", "千瓦时"),
        ("meter_code", "计量电表数", "台"),
    ),
    Domain(
        "L",
        "物流运输",
        "parcel_scan",
        "运单中一个包裹的一次交接记录",
        ("handoff_date", "交接业务日"),
        ("result_code", "S", "已签收"),
        ("RT", "已退回"),
        ("destination", "N", "S", "W"),
        ("shipping_mode", "运输方式", "公路", "航空", "铁路"),
        ("weight_kg", "签收重量", "千克"),
        ("waybill_no", "签收运单数", "票"),
    ),
    Domain(
        "A",
        "天文观测",
        "exposure_record",
        "望远镜对一个观测目标的一帧曝光",
        ("observed_on", "观测业务日"),
        ("frame_grade", "A1", "审核通过"),
        ("Z9", "废片"),
        ("sky_sector", "Q3", "Q8", "Q1"),
        ("band", "观测波段", "红外", "紫外", "可见光"),
        ("duration_sec", "有效曝光时长", "秒"),
        ("target_code", "观测目标数", "个"),
    ),
)


def columns(d: Domain) -> dict[str, str]:
    """
    正式业务说明与表字段共享身份，样例不包含任何个人信息。
    """
    result = {
        "id": "记录主键",
        d.date[0]: d.date[1],
        d.flag[0]: "记录状态",
        d.area[0]: "区域",
        d.category[0]: d.category[1],
        d.amount[0]: d.amount[1] + "原值",
        d.identity[0]: d.identity[1].removesuffix("数") + "标识",
    }
    if d.key == "A":
        # 仅观测域有真实的跨表关联，供外键发现和关联实查使用。
        result["station_id"] = "观测站编号"
    return result


def rows(d: Domain):
    """
    覆盖相邻月份、重复业务标识、相同数值、未生效记录以及退款。
    """
    serial = 0
    offset = DOMAINS.index(d)
    for day in range(61):
        # 各行业均使用已结束的业务日，避免基准随服务器当前日期漂移。
        date = (dt.date(2026, 10, 1) + dt.timedelta(days=day)).isoformat()
        # 不同领域的同名区域使用独立业务编码。
        for area, region in enumerate(d.area[1:]):
            for kind, group in enumerate(d.category[2:]):
                # 每组两条有效记录和一条大值反例，部分对象重复出现，避免计行数冒充去重。
                for item in range(3):
                    serial += 1
                    number = (
                        (day * 13 + area * 31 + kind * 7 + item * 11 + offset * 5) % 73
                        + 4
                        + area * 22
                        + kind * 14
                    )
                    if item == 2:
                        # 排除条件遗漏时可显著改变结果。
                        number += 900
                    elif d.key == "R" and item == 1 and (day + area + kind) % 3 == 0:
                        # 同一天既有收款又有负数退款。
                        number = -number // 3
                    identity = (
                        f"{d.key}{day:02}{area}{kind}{item if (day + area + kind) % 3 == 0 else 0}"
                    )
                    row = (
                        serial,
                        date,
                        d.flag[1] if item < 2 else d.rejected[0],
                        region,
                        group,
                        number,
                        identity,
                    )
                    yield row + (area + 1,) if d.key == "A" else row


def quote(value: str | int) -> str:
    """
    只序列化本文件生成的固定合成值，外部输入不得成为脚本片段。
    """
    return str(value) if isinstance(value, int) else "'" + value.replace("'", "''") + "'"


def statements():
    """
    同一份建表和插入语句可在空白 MySQL 与内存 SQLite 上运行。不会删除既有表。
    """
    yield "CREATE TABLE observatory(id INT PRIMARY KEY, name VARCHAR(32) NOT NULL, audit_ref VARCHAR(32) NOT NULL)"
    yield "INSERT INTO observatory VALUES (1,'晨星台','T1'),(2,'北辰台','T2'),(3,'长空台','T3')"
    for d in DOMAINS:
        # 所有字段都显式建模，保留前导零的类别须按文本写入。
        extra = (
            ", station_id INT NOT NULL, FOREIGN KEY(station_id) REFERENCES observatory(id)"
            if d.key == "A"
            else ""
        )
        yield (
            f"CREATE TABLE {d.table}(id INT PRIMARY KEY, {d.date[0]} DATE NOT NULL, "
            f"{d.flag[0]} VARCHAR(12) NOT NULL, {d.area[0]} VARCHAR(12) NOT NULL, "
            f"{d.category[0]} VARCHAR(32) NOT NULL, {d.amount[0]} INT NOT NULL, "
            f"{d.identity[0]} VARCHAR(32) NOT NULL{extra})"
        )
        lines = ["(" + ",".join(map(quote, row)) + ")" for row in rows(d)]
        for i in range(0, len(lines), 150):
            # 分批写入，便于小内存隔离实例导入。
            yield f"INSERT INTO {d.table} VALUES " + ",".join(lines[i : i + 150])


def memory_source() -> sqlite3.Connection:
    """
    离线复核使用独立关系引擎，写入完成后禁止任何写操作。
    """
    conn = sqlite3.connect(":memory:")
    conn.execute("PRAGMA foreign_keys = ON")
    for sql in statements():
        # 在空白内存库内载入，永不连接用户配置的业务库。
        conn.execute(sql)
    conn.commit()
    conn.execute("PRAGMA query_only = ON")
    return conn


if __name__ == "__main__":
    # 在指定的空白合成库中导入前，先阅读并核对脚本内容。
    print(";\n".join(statements()) + ";")
