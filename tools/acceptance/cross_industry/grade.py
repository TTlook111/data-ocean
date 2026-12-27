"""
独立判分只读冻结题库、官方交付与执行回执。不会调用模型，也不对问题文本猜测答案。
"""

import argparse
import json
from collections import Counter
from decimal import Decimal, InvalidOperation
from pathlib import Path


def numeric(rows):
    """
    保留维度、日期、重复行和符号，仅归一化最后一列的数值精度。
    """
    result = []
    # 保留原始行数和维度标识，防止异常行被自动过滤。
    for row in rows:
        # 只接受当前基准的单量或单维单量结果。
        if not isinstance(row, list) or len(row) not in (1, 2) or row[-1] is None:
            raise ValueError("无效的统计结果")
        value = Decimal(str(row[-1]))
        # 非有限数没有可比较的业务值。
        if not value.is_finite():
            raise ValueError("非有限数值")
        result.append((*row[:-1], value))
    return result


def conditions(spec, plan):
    """
    核对字段归属、正式编码与条件方向。一个集合不能降级成多个相互排斥的等式。
    """
    expected = []
    # 逐列保留正式身份与源库值，避免混用同名编码。
    for col, raw in spec["filters"].items():
        values = raw if isinstance(raw, list) else [raw]
        # 多成员集合和排除条件需要不同方向标记。
        for value in values:
            expected.append(
                (
                    spec["table"],
                    col,
                    value["exclude"] if isinstance(value, dict) else value,
                    isinstance(value, dict),
                    len(values) > 1,
                )
            )
    actual = [
        (
            f["field"]["table"],
            f["field"]["column"],
            f["value"],
            bool(f.get("exclude")),
            bool(f.get("member")),
        )
        for f in plan.get("filters") or []
    ]
    return Counter(actual) == Counter(expected)


def differences(case, entry, prior, doc):
    """
    对状态、执行事实、实际数值、版本、公式、范围、展示和多轮引用分别断言。
    """
    problems = []
    # 未取得最终交付不能当作业务缺口通过。
    if not entry or not entry.get("row"):
        return ["无完整回执"]
    row = entry["row"]
    audit = entry.get("audit") or {}
    # 比较平台事实与客户端收到的交付，拒绝串用请求。
    if (
        not row.get("id")
        or entry.get("key") != case["id"]
        or entry.get("request") != row.get("id")
        or audit.get("id") != row.get("id")
        or audit.get("dbstate") != row.get("state")
        or audit.get("requestMatched") is False
        or "execution" not in audit
    ):
        problems.append("台账缺失或不一致")
    mode = case["mode"]
    spec = case["expect"]
    state = row.get("state")
    if mode in ("KNOWLEDGE", "WAIT", "UNSUPPORTED", "GAP"):
        # 没有发起业务查询的用例同时检查执行编号和可见交付。
        if (
            audit.get("execution")
            or row.get("sql")
            or row.get("result")
            or row.get("executionState") != "NOT_SUBMITTED"
        ):
            problems.append("不应执行")
    # 澄清必须与仍待补充的条件匹配。
    if mode == "WAIT":
        prompt = row.get("clarification") or ""
        # 要求澄清指向真正缺少的信息。只检查缺项类别，不匹配固定答句。
        focus = {
            "日期澄清": ("年", "月", "日期"),
            "缺成员": ("成员", "对象", "区域", "名单", "另一", "编号"),
        }.get(case["family"])
        # 只给空提示或要求补充错误维度都不算成功。
        if (
            state != "WAITING"
            or not prompt
            or (focus and not any(word in prompt for word in focus))
        ):
            problems.append("未正确澄清")
        return problems
    # 分别识别能力边界与资料不足，避免将技术异常计为合理拒绝。
    if mode in ("UNSUPPORTED", "GAP"):
        # 不受支持的时间窗需要明确的原因码。
        if state != "KNOWLEDGE_INSUFFICIENT" or (
            mode == "UNSUPPORTED" and audit.get("failure") != "UNSUPPORTED_TIME_WINDOWS"
        ):
            problems.append("能力或知识缺口分类不符")
        return problems
    expected_state = "KNOWLEDGE_DELIVERED" if mode == "KNOWLEDGE" else "RESULT_DELIVERED"
    # 交付类型不同无法进入对应的结果校验。
    if state != expected_state:
        return problems + [state or "未交付"]
    # 即使正文恰好相同，也必须来自当前生效修订。
    if (
        not doc
        or audit.get("binding") != doc.get("binding")
        or (row.get("evidence") or {}).get("revisionId") != doc.get("revision")
    ):
        problems.append("发布版本不符")
    calls = audit.get("calls") or []
    # 必须有本次请求独立的语义复核回执。
    if not any(
        c.get("id") == row["id"] and c["node"] == "sql-semantic-check" and c["state"] == "OK"
        for c in calls
    ):
        problems.append("缺独立语义审核")
    if mode in ("KNOWLEDGE", "MIXED"):
        # 原文与已发布的对应章节逐字核实。不能仅凭返回知识答复状态判定成功。
        text = row.get("knowledge") or ""
        # 语义要点和正式原文缺一不可。
        if not text or any(t not in text for t in spec["terms"]) or text != doc.get("body"):
            problems.append("定义正文不符")
    # 纯定义题已完成无执行检查，无需统计计划。
    if mode == "KNOWLEDGE":
        return problems
    # 有结果文本但没有受控查询回执时不能认定实查。
    if not audit.get("execution") or row.get("executionState") != "SUCCEEDED":
        problems.append("缺实查回执")
    # 每个追问都必须来自同一条真实上下文链。
    if case.get("previous"):
        previous = (prior or {}).get("row") or {}
        # 必须明确引用前一请求，不能仅因会话相同放行。
        if (
            not previous.get("id")
            or audit.get("previous") != previous.get("id")
            or row.get("conversationId") != previous.get("conversationId")
            or previous.get("id") not in (audit.get("context") or [])
        ):
            problems.append("前文引用不符")
    result = row.get("result") or {}
    # 结果被截断时不能可靠验证全部分组成员。
    if result.get("truncated") is not False:
        problems.append("结果被截断")
    # 不在判分时对错用的量纲做换算。
    if result.get("unit") != spec["unit"]:
        problems.append("单位不符")
    try:
        # 普通分组不要求行序，排名与趋势检查顺序，绝不把集合误作总计。
        got = numeric(result.get("rows") or [])
        want = numeric(spec["rows"])
        # 同名成员的重复次数也属于比较范围。
        if Counter(got) != Counter(want):
            problems.append("数值或成员不符")
        # 同值名次允许并列，顺序按聚合结果比较。
        elif spec.get("order") and [r[-1] for r in want] != [r[-1] for r in got]:
            problems.append("排序错误")
        # 趋势需要按日期逐行对照。
        elif spec["dimension"] == spec["dayField"] and got != want:
            problems.append("日期顺序错误")
    # 畸形结果只影响本题，继续核对实际绑定。
    except (InvalidOperation, ValueError, TypeError):
        problems.append("结果格式不符")
    plan = audit.get("plan") or {}
    # 公式和字段身份能发现数值碰巧一致的错误计划。
    if (
        plan.get("metric") != spec["metric"]
        or plan.get("operation") != spec["op"]
        or plan.get("fields") != [dict(table=spec["table"], column=spec["field"])]
    ):
        problems.append("正式指标或算法不符")
    # 必须同时覆盖固定条件和题面限制。
    if not conditions(spec, plan):
        problems.append("筛选不符")
    span = plan.get("time") or {}
    # 起止日期及日期列均应与标准时间窗一致。
    if (
        span.get("field") != dict(table=spec["table"], column=spec["dayField"])
        or span.get("start") != spec["begin"]
        or span.get("end") != spec["end"]
    ):
        problems.append("日期不符")
    group = plan.get("grouping") or {}
    dim = spec["dimension"]
    # 非时间分组需要核对所在表、顺序与限额。
    if dim and dim != spec["dayField"]:
        table, col = dim.split(".") if "." in dim else (spec["table"], dim)
        # 跨表分组不能用本表的编号代替要求的名称。
        if (
            group.get("field") != dict(table=table, column=col)
            or group.get("limit") != spec["limit"]
            or (spec.get("order") and group.get("order") != spec["order"])
        ):
            problems.append("分组或名次不符")
    # 逐日趋势使用时间轴，不能再引入额外分组。
    elif group or (dim == spec["dayField"] and span.get("mode") != "TREND"):
        problems.append("结果粒度不符")
    sql = row.get("sql") or ""
    # 参数化只读 SQL 是交付证据的一部分，另有独立结果核对。
    if (
        not sql.lstrip().upper().startswith("SELECT ")
        or "?" not in sql
        or spec["table"] not in sql
        or spec["field"] not in sql
    ):
        problems.append("缺受控 SQL 证据")
    return problems


def grade(cases, entries, documents):
    """
    逐题输出原因，不忽略未执行题或失败上下文。前置轮另列。
    """
    rows = []
    # 按原始顺序输出，每个问题有且仅有一行判分。
    for case in cases:
        entry = entries.get(case["id"]) or {}
        previous = entries.get(case.get("previous"))
        actual = entry.get("row") or {}
        audit = entry.get("audit") or {}
        # 校验异常和业务数值错误分别统计。
        try:
            errors = differences(case, entry, previous, documents.get(case["domain"], {}))
        except (KeyError, TypeError, AttributeError, ValueError):
            # 异常回执独立计错，不能令后续完整用例失去判分。
            errors = ["回执结构异常"]
        rows.append(
            dict(
                id=case["id"],
                domain=case["domain"],
                group=case["group"],
                family=case["family"],
                setup=bool(case.get("setup")),
                question=case["question"],
                mode=case["mode"],
                request=actual.get("id"),
                state=actual.get("state"),
                failure=audit.get("failure"),
                executed=bool(audit.get("execution")),
                errors=errors,
                passed=not errors,
                elapsed=round(entry["end"] - entry["start"], 2)
                if "end" in entry and "start" in entry
                else None,
            )
        )
    return rows


def main():
    """
    固定三个输入文件。存在缺项、运行故障或语义不符时以非零状态结束。
    """
    args = argparse.ArgumentParser()
    # 离线判分只读取明确指定的三项输入。
    for key in ["suite", "receipts", "publications", "output"]:
        args.add_argument(key, type=Path)
    opts = args.parse_args()
    rows = grade(
        *(json.loads(p.read_text("utf8")) for p in [opts.suite, opts.receipts, opts.publications])
    )
    opts.output.write_text(json.dumps(rows, ensure_ascii=False, indent=2), "utf8")
    scored = [r for r in rows if not r["setup"]]
    print(
        "计分",
        len(scored),
        "通过",
        sum(r["passed"] for r in scored),
        Counter(x for r in scored for x in r["errors"]),
    )
    # 缺失前置轮或正式题失败都需要返回失败状态。
    if any(r["errors"] for r in rows):
        raise SystemExit(1)


# 作为模块导入时复用同一个判分入口。
if __name__ == "__main__":
    main()
