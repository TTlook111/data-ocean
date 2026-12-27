"""
可复现的 300 题基准。问题文本和标准查询分开保存，执行端只能收到问题及原会话引用。
"""

import json

from fixtures import DOMAINS, REGIONS, Domain, memory_source, quote


def oracle(
    d: Domain,
    day: int,
    *,
    count=False,
    start=None,
    area=None,
    kind=None,
    omit=None,
    group=None,
    order=None,
    limit=None,
    month=11,
):
    """
    从事先指定的统计意图构造标准 SQL。仅从固定合成目录引用列，绝不解析产品返回的 SQL 来生成期望。
    """
    date, valid = d.date[0], d.flag[0]
    region, category = d.area[0], d.category[0]
    dim = {"area": region, "kind": category, "date": date, "station": "observatory.name"}.get(group)
    col, label, unit = d.identity if count else d.amount
    agg = f"COUNT(DISTINCT {col})" if count else f"SUM({col})"
    end = f"2026-{month:02}-{day:02}"
    begin = f"2026-{month:02}-{start:02}" if start else end
    where = [f"{valid}={quote(d.flag[1])}"]
    binds = {valid: d.flag[1]}
    if begin == end:
        # 单日与区间的边界分别核对。
        where.append(f"{date}={quote(end)}")
    else:
        where.append(f"{date} BETWEEN {quote(begin)} AND {quote(end)}")
    # 区域和分类属于独立列，可能同时出现。
    for idx, field, values in [(area, region, d.area[1:]), (kind, category, d.category[2:])]:
        # 省略某个维度不代表限制到其第一个成员。
        if idx is None:
            continue
        # 显式名单和单值分别生成，不复用被测系统的绑定逻辑。
        if isinstance(idx, tuple):
            selected = [values[i] for i in idx]
            where.append(f"{field} IN ({','.join(map(quote, selected))})")
            binds[field] = selected
        else:
            where.append(f"{field}={quote(values[idx])}")
            binds[field] = values[idx]
    if omit is not None:
        # 排除成员有不同的匹配方向。
        where.append(f"{category}<>{quote(d.category[2 + omit])}")
        binds[category] = {"exclude": d.category[2 + omit]}
    source = d.table
    if group == "station":
        # 仅有事实外键的场景才允许按主表名称分组。
        source += " JOIN observatory ON exposure_record.station_id=observatory.id"
    sql = (
        "SELECT "
        + (f"{dim}," if dim else "")
        + agg
        + " FROM "
        + source
        + " WHERE "
        + " AND ".join(where)
    )
    # 按确定次序保存期望行，实际有序要求仍由各题独立声明。
    if dim:
        sql += f" GROUP BY {dim} ORDER BY " + (f"2 {order},1" if order else "1")
    # 排名限制作用于分组后的结果。
    if limit:
        sql += f" LIMIT {limit}"
    return dict(
        sql=sql,
        table=d.table,
        field=col,
        metric=label,
        unit=unit,
        op="COUNT_DISTINCT" if count else "SUM",
        begin=begin,
        end=end,
        dayField=date,
        filters=binds,
        dimension=dim,
        order=order,
        limit=limit,
        valueLabels=dict(zip(d.area[1:], REGIONS, strict=True)) if group == "area" else {},
    )


def single(d: Domain):
    """
    每个行业 50 个独立首问。反例区分口径不足、需澄清和纯知识答复。
    """
    cases = []
    metric, count = d.amount[1], d.identity[1]
    category = d.category[1]
    a, b, c = d.category[2:]

    def add(text, day=1, family="单日", mode="DATA", **options):
        """
        在展示问题和标准数据之间建立稳定的题号，不向产品发送题号或参考答案。
        """
        spec = oracle(d, day, **options) if mode in ("DATA", "MIXED") else {}
        if mode in ("KNOWLEDGE", "MIXED"):
            # 章节原文须具备当前指标、适用范围和明确排除项。
            spec.update(terms=[metric, count, d.flag[2], "不计" + d.rejected[1], d.amount[2]])
        cases.append(
            dict(
                id=f"{d.key}{len(cases) + 1:02}",
                domain=d.key,
                group=d.sector,
                family=family,
                mode=mode,
                question=text,
                expect=spec,
            )
        )

    # 以不同语言形式询问单日数值与明确的业务对象。
    add(f"2026年11月18日的{metric}是多少？", 18)
    add(f"查一下2026-11-07的{metric}，用{d.amount[2]}表示。", 7)
    add(f"2026年10月31日，{metric}合计多少？", 31, month=10)
    add(f"只看北区，2026年11月8日{metric}多少？", 8, "区域", area=0)
    add(f"2026年11月9日南区的{metric}呢？", 9, "区域", area=1)
    add(f"西区在2026年11月23日的{metric}。", 23, "区域", area=2)
    add(f"2026年11月12日，{category}是{a}时的{metric}是多少？", 12, "分类", kind=0)
    add(f"只统计{b}，给我2026年11月11日的{metric}。", 11, "分类", kind=1)
    add(f"{c}的{metric}，日期取2026-11-16。", 16, "分类", kind=2)
    add(f"2026年11月6日，北区的{b}，{metric}是多少？", 6, "交叉筛选", area=0, kind=1)
    add(f"2026-11-25 南区，限定{category}为{a}，统计{metric}。", 25, "交叉筛选", area=1, kind=0)
    add(f"2026年11月17日西区{c}的{metric}合计多少？", 17, "交叉筛选", area=2, kind=2)
    add(f"2026年11月15日的{count}是多少？", 15, "去重", count=True)
    add(f"2026年10月26日统计{count}，同一标识只算一次。", 26, "去重", count=True, month=10)
    add(f"仅北区，2026-11-10 的{count}。", 10, "去重", area=0, count=True)
    add(f"2026年11月14日，南区的{count}有多少？", 14, "去重", area=1, count=True)
    add(f"2026年11月19日只算{a}的{count}。", 19, "去重", kind=0, count=True)
    add(f"2026年11月21日，西区的{b}对应的{count}。", 21, "交叉去重", area=2, kind=1, count=True)
    # 分组、排序、限量是不同的交付要求，不能用一个总数代替。
    add(f"按区域列出2026年11月22日各自的{metric}。", 22, "分组", group="area")
    add(f"2026-11-24 各{category}的{metric}分别是多少？", 24, "分组", group="kind")
    add(f"2026年11月13日的{count}按区域分别统计。", 13, "分组去重", group="area", count=True)
    add(f"按{category}分别看2026年11月27日的{count}。", 27, "分组去重", group="kind", count=True)
    add(f"2026年11月3日只看南区，按{category}展示{metric}。", 3, "分组筛选", group="kind", area=1)
    add(f"2026年11月5日的{metric}按区域分组，只统计{c}。", 5, "分组筛选", group="area", kind=2)
    add(f"2026年11月10日，按区域列出{metric}，从高到低排。", 10, "排序", group="area", order="DESC")
    add(
        f"2026年11月8日按{category}统计{metric}，按数值升序。", 8, "排序", group="kind", order="ASC"
    )
    add(
        f"2026年11月11日{metric}最高的两个区域和对应数值。",
        11,
        "排名",
        group="area",
        order="DESC",
        limit=2,
    )
    add(
        f"2026年11月22日，按{metric}从高到低给出前两名{category}和数值。",
        22,
        "排名",
        group="kind",
        order="DESC",
        limit=2,
    )
    # 连续业务日、简称日期与月份限定。
    add(f"2026年11月15日至17日每天的{metric}分别是多少？", 17, "趋势", start=15, group="date")
    add(f"2026年11月20日到24日，北区{metric}逐日走势。", 24, "趋势", start=20, group="date", area=0)
    add(
        f"从2026年10月26日到10月31日，按天给出{metric}。",
        31,
        "趋势",
        start=26,
        month=10,
        group="date",
    )
    add(f"查2026年11月2日至5日每天的{count}。", 5, "逐日去重", count=True, group="date", start=2)
    add(
        f"2026年11月11日至13日每天的{a}的{metric}是多少？",
        13,
        "趋势",
        start=11,
        group="date",
        kind=0,
    )
    add(f"2026年11月2日，仅算北区和南区，合并统计{metric}。", 2, "成员清单", area=(0, 1))
    add(f"只看{a}和{c}两类合计，2026年11月26日的{metric}是多少？", 26, "成员清单", kind=(0, 2))
    add(f"2026年11月9日，排除{b}后{metric}总共是多少？", 9, "排除", omit=1)
    add(f"2026年11月4日南区的{metric}，不包含{c}。", 4, "排除", area=1, omit=2)
    if d.key == "I":
        # 快照既不能跨日求和，也不能用最后一天代替明确的逐日要求。
        add("2026年11月1日至7日每天的可售库存各有多少箱？", 7, "快照", group="date", start=1)
        add("截至2026年10月30日日末，冷藏的可售库存有多少箱？", 30, "快照", month=10, kind=0)
        add("盘点日为2026年11月29日，按区域列出在库品种数。", 29, "快照", group="area", count=True)
    else:
        # 流量统计可跨日累积。
        add(f"2026年11月3日到7日的{metric}总计多少？", 7, "区间", start=3)
        add(f"2026年10月整月，南区的{metric}合计多少？", 31, "整月", month=10, start=1, area=1)
        add(f"2026年11月1日至6日，合计的{count}是多少？", 6, "区间去重", start=1, count=True)
    if d.key == "A":
        # 完整外键、唯一主档和逐项依赖的联合验证。
        add("2026年11月22日各观测站名称对应的有效曝光时长是多少秒？", 22, "跨表", group="station")
        add(
            "2026年11月3日，按观测站名称分别统计观测目标数。",
            3,
            "跨表",
            group="station",
            count=True,
        )
    else:
        add(
            f"统计2026年11月15日北区的{count}，按{category}分别列出。",
            15,
            "分组去重",
            area=0,
            count=True,
            group="kind",
        )
        add(
            f"查2026年11月23日各区域{a}的{count}。",
            23,
            "分组去重",
            kind=0,
            count=True,
            group="area",
        )
    # 定义题不得派发业务 SQL，混合题必须同时返回同版定义与数据。
    add(f"{metric}怎么定义？只说明统计口径，不查数值。", family="定义", mode="KNOWLEDGE")
    add(f"{count}如何去重？请引用已发布的说明，不用查询数据。", family="定义", mode="KNOWLEDGE")
    add(f"仅解释{metric}的口径，{d.rejected[1]}是否计入？", family="边界说明", mode="KNOWLEDGE")
    add(f"请说明{metric}的口径，同时查2026年11月14日的实际数值。", 14, "混合", mode="MIXED")
    add(f"给出{count}的定义和2026年11月2日的实际{count}。", 2, "混合", mode="MIXED", count=True)
    add(f"我只知道是15号，年月还没确定。那天的{metric}是多少？", family="日期澄清", mode="WAIT")
    add(
        f"想看两个区域合在一起的{metric}，2026年11月6日，先说一个北区，另一个待补。",
        family="缺成员",
        mode="WAIT",
    )
    add(
        f"只查询2026年11月3日和2026年11月19日这两个独立日期的{metric}，不要中间日期。",
        family="多窗口",
        mode="UNSUPPORTED",
    )
    assert len(cases) == 50
    return cases


def conversations(d: Domain):
    """
    每个领域两组，每组一条独立的前置查询和五条计分追问。前置轮不占 300 题配额。
    """
    for idx in range(2):
        # 第一组保持区域仅换日期，第二组保持日期并交替替换筛选值。
        prefix = f"M{d.key}{idx + 1}"
        metric = d.amount[1] if not idx else d.identity[1]
        question = f"2026年11月12日北区的{metric}是多少？"
        yield dict(
            id=prefix + "0",
            domain=d.key,
            group="多轮追问",
            family="前置",
            mode="DATA",
            question=question,
            expect=oracle(d, 12, count=bool(idx), area=0),
            setup=True,
        )
        times = [13, 14, 13, 19, 20]
        areas = [1, 2, 0, 2, 1]
        edits = [
            "第二天呢？",
            "再往后一天呢？",
            "前一天呢？",
            "日期改成2026年11月19日，其他不变。",
            "次日呢？",
        ]
        changes = [
            "区域改为南区。",
            "再换成西区。",
            "只把区域改回北区。",
            "换成西区，时间不动。",
            "区域改为南区，沿用上次口径。",
        ]
        for step in range(1, 6):
            # 逐轮期望由固定脚本确定，不从上一轮产品响应倒推正确答案。
            day = 12 if idx else times[step - 1]
            region = areas[step - 1] if idx else 0
            yield dict(
                id=prefix + str(step),
                domain=d.key,
                group="多轮追问",
                family="替换筛选" if idx else "日期承接",
                mode="DATA",
                question=(changes if idx else edits)[step - 1],
                previous=prefix + str(step - 1),
                expect=oracle(d, day, count=bool(idx), area=region),
            )


def generate():
    """
    使用独立 SQL 引擎计算标准结果，固定无数据操作的预期状态。
    """
    conn = memory_source()
    cases = []
    for d in DOMAINS:
        # 每个领域顺序独立，只有显式 previous 才能继承条件。
        for case in [*single(d), *conversations(d)]:
            spec = case["expect"]
            # 仅数据题和混合题从合成库计算标准值。
            if "sql" in spec:
                spec["rows"] = [[str(x) for x in r] for r in conn.execute(spec["sql"])]
                # 本基准每个统计查询都有有效行，建题时先拒绝无效样例。
                if not spec["rows"] or any("None" in row for row in spec["rows"]):
                    raise ValueError(case["id"])
            cases.append(case)
    conn.close()
    return cases


# 单独执行时只输出题库，不请求产品服务。
if __name__ == "__main__":
    print(json.dumps(generate(), ensure_ascii=False, indent=2))
