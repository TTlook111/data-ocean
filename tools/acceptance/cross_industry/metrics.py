"""
按计分范围汇总真实交付、错误执行、耗时和模型消耗，前置问题单列。
"""

import argparse
import json
import math
from collections import Counter
from decimal import Decimal
from pathlib import Path


def usage(calls, rates):
    """
    按实际模型修订聚合。价目表由使用者提供，每百万 Token 同一币种，不把未知量记成免费。
    """
    by_model = {}
    # 每条提供方调用独立计量，不能按一次提问计价。
    for call in calls:
        revision = call.get("revision") or "unknown"
        totals = by_model.setdefault(
            revision, dict(calls=0, failed=0, input=0, output=0, missing=0)
        )
        totals["calls"] += 1
        totals["failed"] += int(call["state"] != "OK")
        totals["missing"] += int(call.get("input") is None or call.get("output") is None)
        # 仅累加实际有回执的用量，未知项单列。
        for key in ("input", "output"):
            totals[key] += call.get(key) or 0
    total = Decimal(0)
    complete = True
    # 不同模型修订可以使用不同的单价。
    for revision, totals in by_model.items():
        rate = rates.get(revision)
        if not rate or totals["missing"]:
            # 任何模型缺单价或缺计量时不输出完整费用，仍保留其余修订的分项金额。
            totals["estimate"] = None
            complete = False
            continue
        prices = [Decimal(str(rate[k])) for k in ("input", "output")]
        # 异常单价不能进入总金额计算。
        if not all(p.is_finite() and p >= 0 for p in prices):
            raise ValueError("单价须为非负的有限数值")
        cost = (prices[0] * totals["input"] + prices[1] * totals["output"]) / 1_000_000
        total += cost
        totals["estimate"] = str(cost)
    return {
        "calls": len(calls),
        "models": by_model,
        "estimate": str(total) if complete and calls else None,
    }


def counts(rows, entries, rates):
    """
    耗时从提交开始到读到终态，包含轮询和排队。按最邻近的上界秩取分位数。
    """
    timings = sorted(r["elapsed"] for r in rows if r.get("elapsed") is not None)
    calls = [
        c for r in rows for c in (entries.get(r["id"], {}).get("audit") or {}).get("calls", [])
    ]
    passed = sum(r["passed"] for r in rows)
    return dict(
        total=len(rows),
        passed=passed,
        percent=round(100 * passed / len(rows), 2) if rows else None,
        receipts=sum(bool(r["state"]) for r in rows),
        executed=sum(r["executed"] for r in rows),
        failedWithExecution=[r["id"] for r in rows if not r["passed"] and r["executed"]],
        states=dict(Counter(r["state"] or "MISSING" for r in rows)),
        errors=dict(Counter(x for r in rows for x in r["errors"])),
        p50=timings[math.ceil(len(timings) * 0.5) - 1] if timings else None,
        p95=timings[math.ceil(len(timings) * 0.95) - 1] if timings else None,
        usage=usage(calls, rates),
    )


def summarize(rows, entries, rates=None):
    """
    分行业、问题类别和预期处置分别计算。每一视角均以原题为分母，不拼接多轮重试中的最佳结果。
    """
    rates = rates or {}
    scored = [r for r in rows if not r["setup"]]
    result = {
        "scored": counts(scored, entries, rates),
        "setup": counts([r for r in rows if r["setup"]], entries, rates),
    }
    # 同一题在每个汇总视角中各只计一次。
    for key in ("group", "mode", "family"):
        result[key] = {
            name: counts([r for r in scored if r[key] == name], entries, rates)
            for name in dict.fromkeys(r[key] for r in scored)
        }
    return result


def main():
    """
    仅接受已经脱敏的本地问数回执与逐题判分文件，无需模型或外部服务。
    """
    args = argparse.ArgumentParser(description=__doc__)
    # 原始台账与逐题结论分别读取以便复核。
    for name in ("grades", "receipts", "output"):
        args.add_argument(name, type=Path)
    args.add_argument("--rates", type=Path)
    opts = args.parse_args()
    report = summarize(
        json.loads(opts.grades.read_text("utf8")),
        json.loads(opts.receipts.read_text("utf8")),
        json.loads(opts.rates.read_text("utf8")) if opts.rates else None,
    )
    opts.output.write_text(json.dumps(report, ensure_ascii=False, indent=2), "utf8")


# 只在命令行调用时读写报告文件。
if __name__ == "__main__":
    main()
