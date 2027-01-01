"""
按冻结题号对比两次独立判分，保留未提交的题与答对变错的回退。
"""

import argparse
import json
from pathlib import Path


def read(path: Path, excluded: set[str]) -> dict:
    """
    只接收同一批独立判分输出，不读取模型正文或数据库。
    """
    rows = {}
    for item in json.loads(path.read_text(encoding="utf-8")):
        # 重复提交不能当成另一道新题。
        key = item["id"]
        if key in rows or type(item["ok"]) is not bool:
            raise ValueError("题号重复或缺少判分")
        rows[key] = item
    if not excluded <= rows.keys():
        # 错误排除项会造成分母不一致。
        raise ValueError("排除项不在题单")
    return {key: row for key, row in rows.items() if key not in excluded}


def compare(before: dict, after: dict) -> dict:
    """
    逐题比较正确交付与无效等待，分开首问和追问。
    """
    if not before or before.keys() != after.keys():
        # 禁止把缺少前提的题从后测移除。
        raise ValueError("题单不同或为空")
    groups = {}
    for key, row in after.items():
        # 原题、历史和判分类型必须保持一致。
        old = before[key]
        if any(
            row.get(k) != old.get(k) for k in ("question", "type", "prior", "industry")
        ):
            raise ValueError(f"题目变化 {key}")
        kind = row["type"]
        if kind == "RESULT_DELIVERED":
            # 与非数值类的正确拒绝分别计分。
            kind = "追问" if row.get("prior") else "首问"
        for name in ("总计", kind, row["industry"]):
            # 每行保留同题的变化方向，失败原因由原始受控回执追溯。
            group = groups.setdefault(
                name,
                {
                    "total": 0,
                    "correct": 0,
                    "fixed": [],
                    "lost": [],
                    "blocked": [],
                    "wrong": [],
                    "failed_after_dispatch": [],
                    "outcomes": {},
                },
            )
            group["total"] += 1
            group["correct"] += int(row["ok"])
            if row["ok"] != old["ok"]:
                group["fixed" if row["ok"] else "lost"].append(key)
            if row["state"] == "BLOCKED":
                group["blocked"].append(key)
            # 派发后失败与错误交付对应不同责任环节。分母包含所有未提交题。
            group["outcomes"].setdefault(row["state"], []).append(key)
            if not row["ok"]:
                if row["state"] in ("RESULT_DELIVERED", "KNOWLEDGE_DELIVERED"):
                    group["wrong"].append(key)
                elif row.get("sent"):
                    group["failed_after_dispatch"].append(key)
    # 以每个实际对话根为单位核对完整链条，避免仅末轮碰巧正确就算成功。
    chains = {}
    for key, row in after.items():
        if not row.get("prior"):
            continue
        path = {key}
        parent = row["prior"]
        while parent:
            if parent not in after or parent in path:
                raise ValueError(f"存在循环或缺失上文 {key}")
            path.add(parent)
            root = parent
            parent = after[root].get("prior")
        chains.setdefault(root, set()).update(path)
    dialogs = {"total": len(chains), "correct": 0, "fixed": [], "lost": []}
    for root, members in chains.items():
        # 保留同一上文下的所有分支，包括因上轮失败而未提交的题。
        old_ok = all(before[key]["ok"] for key in members)
        new_ok = all(after[key]["ok"] for key in members)
        dialogs["correct"] += int(new_ok)
        if old_ok != new_ok:
            dialogs["fixed" if new_ok else "lost"].append(root)
    groups["整段对话"] = dialogs
    return groups


def engine_coverage(cases: dict, receipts: list[dict]) -> dict:
    """用实际执行节点和模型台账证明取数没有走旧提案。未提交、权限前置拦截单列。"""
    index = {row["id"]: row for row in receipts}
    if len(index) != len(receipts):
        raise ValueError("重复执行回执")
    result = {
        "submitted": 0,
        "engine": [],
        "member": [],
        "before_engine": [],
        "blocked": [],
        "legacy": [],
    }
    seen = set()
    for key, row in cases.items():
        rid = row.get("request")
        if not rid and row.get("state") == "BLOCKED":
            result["blocked"].append(key)
            continue
        if not rid or rid in seen or rid not in index:
            raise ValueError(f"执行回执缺失或重复 {key}")
        seen.add(rid)
        entry = index[rid]
        result["submitted"] += 1
        steps = set((entry.get("steps") or "").split(","))
        nodes = set((entry.get("nodes") or "").split(","))
        # 旧代码即使没有产出答案也要计入。取数前被规则挡住的问题不能记成引擎完成。
        if (
            entry.get("ver") != 7
            or entry.get("gen") not in (0, "0")
            or steps
            & {"route", "bind", "plan", "repair-parameter", "rebind", "verify-member"}
            or nodes & {"sql-generate", "sql-repair", "sql-fix"}
        ):
            result["legacy"].append(key)
        if "engine-member" in steps:
            result["member"].append(key)
        if "engine" in steps:
            result["engine"].append(key)
        elif row.get("sent") or row["state"] in (
            "RESULT_DELIVERED",
            "KNOWLEDGE_DELIVERED",
        ):
            raise ValueError(f"交付或派发没有引擎回执 {key}")
        else:
            result["before_engine"].append(key)
    return result


if __name__ == "__main__":
    # 排除旧题必须显式指定并同时应用于两组。
    parser = argparse.ArgumentParser()
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("--exclude", action="append", default=[])
    parser.add_argument("--receipts", type=Path)
    args = parser.parse_args()
    omitted = set(args.exclude)
    after = read(args.after, omitted)
    result = compare(read(args.before, omitted), after)
    if args.receipts:
        # 未附台账时只能比较准确率，不能声称没有旧入口。
        receipts = json.loads(args.receipts.read_text(encoding="utf-8"))
        result["路由核对"] = engine_coverage(after, receipts)
    print(json.dumps(result, ensure_ascii=False))
    if args.receipts and result["路由核对"]["legacy"]:
        raise SystemExit(1)
