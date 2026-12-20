"""
只读核对问数验收回执的执行边界及与基线的业务差异，不连接数据库或模型。
"""

import argparse
import json
from collections import Counter
from pathlib import Path


def read(path: Path) -> dict:
    """
    接受验收工具输出的题号到实际台账映射，拒绝空批次。
    """
    batch = json.loads(path.read_text("utf-8-sig"))
    if not isinstance(batch, dict) or not batch:
        raise ValueError("缺少验收台账")
    return {key: item["db"] for key, item in batch.items()}


def check(batch: dict, baseline: dict) -> dict:
    """
    历史编号按批次映射，只对齐原始问题和上轮身份，不依赖新请求的随机编号。
    """
    if batch.keys() != baseline.keys():
        raise ValueError("题号集合不同")
    failures = {}
    old_ids = {row["id"]: key for key, row in baseline.items()}
    new_ids = {row["id"]: key for key, row in batch.items()}
    if len(old_ids) != len(baseline) or len(new_ids) != len(batch):
        raise ValueError("同一请求被重复计分")
    for key, row in batch.items():
        # 比较实际交付及上游请求，不能用重试结果覆盖其他题。
        old = baseline[key]
        errors = [
            field
            for field in ("source", "question", "state", "execution", "rows", "unit")
            if old[field] != row[field]
        ]
        for field in ("previous", "conversation"):
            # 批内上下文按题号比较，允许单独导出的片段保留相同的外部引用。
            if old_ids.get(old[field], old[field]) != new_ids.get(
                row[field], row[field]
            ):
                errors.append(field)
        if row["state"] == "RESULT_DELIVERED":
            # 核实真实许可及固定发布来源，额外检查物理计算输入和过滤。
            plan = row["plan"] or {}
            refs = (row.get("usage") or {}).get("knowledge") or []
            if not (
                row.get("sql")
                and row.get("permit")
                and row["execution"] == "SUCCEEDED"
                and row.get("binding")
                and refs
                and plan.get("binding") == row["binding"]
                and all(ref["bindingId"] == row["binding"] for ref in refs)
            ):
                errors.append("执行许可或证据")
            if not all(
                row.get(flag) for flag in ("actorEqual", "authEqual", "ruleEqual")
            ):
                errors.append("权限边界")
            for field in (
                "metric",
                "operation",
                "fields",
                "time",
                "grouping",
                "filters",
            ):
                if (old["plan"] or {}).get(field) != plan.get(field):
                    errors.append(field)
        elif row["state"] == "KNOWLEDGE_DELIVERED":
            # 只可交付原发布章节。单纯缺少 SQL 不能证明版本、章节或当前授权正确。
            plan = row.get("plan") or {}
            proof = row.get("evidence") or {}
            if (
                row["execution"] != "NOT_SUBMITTED"
                or row.get("permit")
                or row.get("sql")
                or row.get("rows") is not None
            ):
                errors.append("知识答复存在业务执行或结果")
            if not (
                row.get("binding")
                and plan.get("decision") == "KNOWLEDGE"
                and plan.get("binding") == row["binding"]
                and type(plan.get("section")) is int
                and 0 <= plan["section"] < 12
                and proof.get("fragment") == plan["section"]
                and proof.get("revisionId")
                and proof == old.get("evidence")
                and old.get("binding") == row["binding"]
            ):
                errors.append("章节依据")
            if not all(
                row.get(flag) for flag in ("actorEqual", "authEqual", "ruleEqual")
            ):
                errors.append("权限边界")
        elif row["state"] in ("WAITING", "WAIT_EXPIRED", "KNOWLEDGE_INSUFFICIENT") and (
            row["execution"] != "NOT_SUBMITTED"
            or row.get("permit")
            or row.get("rows") is not None
        ):
            # 未获准的请求不能有业务执行或交付。
            errors.append("未交付却已派发")
        if errors:
            failures[key] = errors
    return failures


def main() -> None:
    """
    输出题号、状态计数及差异字段，业务值和 SQL 不写日志。
    """
    parser = argparse.ArgumentParser()
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    batch = read(args.candidate)
    failures = check(batch, read(args.baseline))
    print(
        json.dumps(
            {
                "states": Counter(r["state"] for r in batch.values()),
                "differences": failures,
            },
            ensure_ascii=False,
        )
    )
    if failures:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
