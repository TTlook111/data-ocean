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


if __name__ == "__main__":
    # 排除旧题必须显式指定并同时应用于两组。
    parser = argparse.ArgumentParser()
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("--exclude", action="append", default=[])
    args = parser.parse_args()
    omitted = set(args.exclude)
    print(
        json.dumps(
            compare(read(args.before, omitted), read(args.after, omitted)),
            ensure_ascii=False,
        )
    )
