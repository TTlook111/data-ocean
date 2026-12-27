"""
用实际问数协议逐组执行冻结题库。问题和会话引用是唯一进入产品的测试输入。
"""

import hashlib
import json
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ACTIVE = {
    "SUBMITTED",
    "PENDING_DISPATCH",
    "QUEUED",
    "RUNNING",
    "RETRIEVING",
    "GENERATING",
    "CHECKING",
    "EXECUTING",
    "FINALIZING",
}


def write(path: Path, row: dict):
    """
    通过同目录原子替换保存回执，永不保存服务端登录材料。
    """
    part = path.with_suffix(".part")
    part.write_text(json.dumps(row, ensure_ascii=False, indent=2), "utf8")
    part.replace(path)


def manifest(questions, source):
    """
    调度与事后取证必须核对同一个题库指纹，包含所有预期值和会话依赖。
    """
    digest = hashlib.sha256(
        json.dumps(questions, ensure_ascii=False, sort_keys=True).encode()
    ).hexdigest()
    return {"source": str(source), "sha256": digest, "count": len(questions)}


def execute(api, questions, source, directory, *, workers=3, selected=None):
    """
    每个会话串行，不同会话有限并发。中断后仅回查既有命令，不因超时重发。
    """
    root = Path(directory)
    root.mkdir(parents=True, exist_ok=True)
    # 防止误用高并发以及未确认的目标地址。
    if not 1 <= workers <= 8 or not str(source).isdigit():
        raise ValueError("需要受限并发量和明确的数据源")
    marker = root / "manifest.json"
    identity = manifest(questions, source)
    # 上次运行的题库、标准答案及来源不可被当前输入替换。
    if marker.exists() and json.loads(marker.read_text("utf8")) != identity:
        raise ValueError("回执目录中的原题库或来源已改变")
    # 目录没有来源证明时禁止接管其中的旧文件。
    if not marker.exists() and any(root.iterdir()):
        raise ValueError("回执目录非空且缺少原始清单")
    write(marker, identity)
    groups = {}
    chain = {}
    for case in questions:
        # 只按先后依赖组织调度，不对业务用语做判断。
        key = case["id"]
        # 题号用作文件名，同时决定会话依赖。
        if not key.isalnum() or key in chain:
            raise ValueError("用例编号必须唯一且仅含字母数字")
        parent = case.get("previous")
        # 禁止分叉和回引旧分支导致前置语境失真。
        if parent and (parent not in chain or groups[chain[parent]][-1]["id"] != parent):
            raise ValueError("追问只能引用同一组的上一轮")
        chain[key] = chain[parent] if parent else key
        groups.setdefault(chain[key], []).append(case)
    # 未知的筛选编号不能静默变成空运行。
    if selected is not None and not set(selected) <= chain.keys():
        raise ValueError("选取了未定义的用例")

    def turn(case, prior):
        """
        先持久化命令号，再提交；丢失响应时只用原键和原会话读回。
        """
        key = case["id"]
        path = root / (key + ".json")
        old = path.exists()
        entry = (
            json.loads(path.read_text("utf8"))
            if old
            else {"key": key, "command": str(uuid.uuid4()), "start": time.time()}
        )
        # 恢复已完成步骤时不重复创建问题。
        if "row" in entry:
            return entry["row"]
        # 仅没有受理单号的请求需要提交或按原命令核实。
        if "request" not in entry:
            payload = {
                "sourceId": str(source),
                "question": case["question"],
                "inheritContext": bool(prior),
            }
            if prior:
                # 不接受重组其他会话的上下文。
                payload.update(previousId=prior["id"], conversationId=prior["conversationId"])
            # 首次提交前先持久化命令，避免请求发出后丢失身份。
            if not old:
                write(path, entry)
                # 已经可能到达平台的请求不能以新命令重试。
                try:
                    result = api("/query/requests", payload, command=entry["command"])
                except (OSError, RuntimeError, ValueError):
                    # 只有回执能证明服务端是否已经受理，不能用不同命令补发。
                    result = None
            else:
                result = None
            # 未确认的写操作只能通过原会话回查。
            if not result:
                uri = "/query/requests/receipt?sourceId=" + str(source)
                # 追问的原命令必须带上最初的会话身份。
                if prior:
                    uri += "&conversationId=" + str(uuid.UUID(prior["conversationId"]))
                result = api(uri, command=entry["command"])
            # 没有可靠受理证据时阻断当前依赖链。
            if not result or not result.get("id"):
                raise RuntimeError("UNCONFIRMED_COMMAND")
            entry["request"] = str(uuid.UUID(result["id"]))
            write(path, entry)
        deadline = time.monotonic() + 195
        while time.monotonic() < deadline:
            # 只轮询本人已受理的请求，未结算不能冒充业务失败或重新执行。
            row = api("/query/requests/" + entry["request"])
            # 处理中状态继续回读，禁止把中间快照写成最终结果。
            if row["state"] not in ACTIVE:
                # 单号必须与原受理单一致。
                if row["id"] != entry["request"]:
                    raise ValueError("UNEXPECTED_REQUEST")
                visible = (
                    "id",
                    "conversationId",
                    "previousId",
                    "state",
                    "failureDetail",
                    "executionState",
                    "clarification",
                    "executedAt",
                    "sql",
                    "result",
                    "knowledge",
                    "evidence",
                )
                entry["row"] = {k: row.get(k) for k in visible}
                entry["end"] = time.time()
                write(path, entry)
                print(key, row["state"], round(entry["end"] - entry["start"], 1), flush=True)
                return entry["row"]
            time.sleep(1.4)
        raise TimeoutError("AWAITING_RECEIPT")

    def run(group):
        """
        未完成的父轮阻断本会话，不影响其余独立用例。保留回查线索。
        """
        previous = None
        # 同一会话内严格顺序执行。
        for case in group:
            # 暂停只阻止新步骤，不取消其他已受理的查询。
            if (root / "PAUSE").exists():
                return
            # 仅将成功读到的上一步交给追问。
            try:
                previous = turn(case, previous)
            except Exception as error:
                # 禁止打印请求体、认证信息及提供方响应。
                print("READ_ERROR", case["id"], type(error).__name__, flush=True)
                return

    lanes = []
    for group in groups.values():
        # 重测指定追问时保留其前置步骤，已完成步骤直接复用回执。
        if selected is not None:
            indexes = [idx for idx, c in enumerate(group) if c["id"] in selected]
            # 未命中选取范围的会话完全跳过。
            if not indexes:
                continue
            group = group[: max(indexes) + 1]
        lanes.append(group)
    # 线程池只在本次评测中存在，结束前等待全部在途会话。
    with ThreadPoolExecutor(max_workers=workers) as pool:
        list(pool.map(run, lanes))
