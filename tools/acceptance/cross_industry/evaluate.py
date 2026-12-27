"""
仅在隔离机回环接口运行合成问数。业务 SQL 只交给只读校对账号，平台只查本次请求的证据。
"""

import argparse
import json
import re
import subprocess
import uuid
from http.client import HTTPConnection
from http.cookies import SimpleCookie
from pathlib import Path
from threading import Lock
from urllib.parse import urlsplit

from fixtures import statements
from grade import grade
from metrics import summarize
from runner import execute, manifest, write
from suite import generate


def loopback_port(url: str) -> int:
    """
    拒绝无端口、凭据、路径和跳转。HTTP 客户端不跟随重定向，不读取代理变量。
    """
    parsed = urlsplit(url)
    # 只承认显式回环地址，防止自动把合成账号发往其他主机。
    if not parsed.port or url != f"http://127.0.0.1:{parsed.port}":
        raise ValueError("仅支持指定端口的 IPv4 回环地址")
    return parsed.port


class Session:
    """
    每次调用使用独立连接，线程共享同一合成用户会话，认证材料仅存在于内存。
    """

    def __init__(self, url):
        """
        同一轮询问只维护一个用户的回环会话。
        """
        self.port = loopback_port(url)
        self.cookies = {}
        self.lock = Lock()

    def __call__(self, path, body=None, *, command=None):
        """
        只发送问数及其会话所需请求。写入先取本会话防伪令牌。
        """
        # 评测客户端不提供通用业务写入能力。
        if not path.startswith(("/query/", "/auth/")):
            raise ValueError("请求超出问数验收范围")
        headers = {"Content-Type": "application/json"}
        data = None
        # 每次写操作重新取得当前会话的防伪令牌。
        if body is not None:
            csrf = self("/auth/csrf")
            headers[csrf["headerName"]] = csrf["token"]
            headers["Idempotency-Key"] = command or str(uuid.uuid4())
            data = json.dumps(body, ensure_ascii=False).encode()
        elif command:
            # 超时只查原命令，不再次提交。
            headers["Idempotency-Key"] = command
        # 生成请求头时读取一致的会话快照，不在锁内等网络。
        with self.lock:
            headers["Cookie"] = "; ".join(f"{k}={v}" for k, v in self.cookies.items())
        client = HTTPConnection("127.0.0.1", self.port, timeout=155)
        # 连接只服务这次调用，出错时也须关闭。
        try:
            client.request("GET" if data is None else "POST", "/api/v1" + path, data, headers)
            response = client.getresponse()
            # 非成功响应不解析为业务答案，重定向也不跟随。
            if not 200 <= response.status < 300:
                raise RuntimeError(f"验收接口状态 {response.status}")
            # 同一合成用户的多个执行线程共用最新会话。
            with self.lock:
                # 服务端可能在同一响应分别设置多个 Cookie。
                for key, value in response.getheaders():
                    # 不把其他响应头写入后续请求。
                    if key.lower() == "set-cookie":
                        self.cookies.update({k: v.value for k, v in SimpleCookie(value).items()})
            payload = json.loads(response.read())
            # HTTP 成功仍可能包含业务拒绝。
            if payload.get("code") != 200:
                raise RuntimeError("验收接口拒绝请求")
            return payload["data"]
        finally:
            client.close()


def read_only(profile: Path, sql: str) -> list[str]:
    """
    客户端配置指向独立的只读账号，明确使用只读事务。不打印配置、SQL 或客户端错误原文。
    """
    config = profile.resolve(strict=True)
    command = [
        "mysql",
        "--defaults-file=" + str(config),
        "--protocol=TCP",
        "--host=127.0.0.1",
        "--default-character-set=utf8mb4",
        "--batch",
        "--raw",
        "--skip-column-names",
    ]
    statement = "START TRANSACTION READ ONLY;\n" + sql + ";\nCOMMIT;"
    proc = subprocess.run(
        command, input=statement, text=True, capture_output=True, encoding="utf8", timeout=100
    )
    # 客户端诊断可能含连接信息，不原样抛出。
    if proc.returncode:
        raise RuntimeError("隔离只读核对失败，请核对数据库、账号、连接和表结构")
    return proc.stdout.splitlines()


def verify_business(profile, cases):
    """
    只执行由本地固定模板生成的标准 SQL。禁止读取外部题库的 SQL 作为执行指令。
    """
    queries = []
    wanted = {}
    # 预期来自当前版本冻结的模板。
    for case in cases:
        spec = case["expect"]
        # 只对需要实际数值的用例生成数据库核对语句。
        if spec.get("sql"):
            queries.extend(["SELECT 'BEGIN_" + case["id"] + "'", spec["sql"]])
            wanted[case["id"]] = spec["rows"]
    got = {}
    # 同一事务返回的多个结果集依靠题号划分。
    for line in read_only(profile, ";\n".join(queries)):
        # 分组查询可能一个题号对应多行。
        if line.startswith("BEGIN_"):
            key = line[6:]
            got[key] = []
        else:
            got[key].append(line.split("\t"))
    # 任一引擎返回不一致都要在模型调用前停止。
    if got != wanted:
        raise ValueError("MySQL 预期与独立 SQLite 计算不一致，停止调用模型")
    return got


def collect(profile, root, source, cases):
    """
    仅按源和受理单号读取指定台账。缺失的记录由评分器拒绝，不用预期补实际。
    """
    # 只允许规范十进制来源编号进入取证 SQL。
    if not re.fullmatch("[1-9][0-9]{0,18}", source):
        raise ValueError("无效数据源")
    entries = {}
    by_id = {}
    for case in cases:
        # 只读取冻结清单列出的题目，不收集该账号的其他请求。
        path = root / (case["id"] + ".json")
        # 尚未提交的用例仍由评分器计入分母。
        if not path.exists():
            continue
        item = json.loads(path.read_text("utf8"))
        command = item.pop("command", None)
        if item.get("request"):
            # 同一次命令只能归到原定的题号。
            rid = str(uuid.UUID(item["request"]))
            # 禁止某一题借用另一个用例的成功记录。
            if rid in by_id or item.get("key") != case["id"]:
                raise ValueError("重复或错配的请求")
            by_id[rid] = (item, case, command)
        entries[case["id"]] = item
    # 没有受理凭据时避免无条件查询平台表。
    if not by_id:
        return entries
    # 拼接前仅保留上面规范化的 UUID 和十进制数据源编号。
    selected = ",".join("'" + rid + "'" for rid in by_id)
    sql = f"""SELECT JSON_OBJECT(
       'id',q.id,'previous',q.previous_id,'plan',q.reasoning->'$.plan',
       'question',q.question,'command',q.command_id,'conversation',q.conversation_id,
       'inherited',CAST(q.inherit_context AS UNSIGNED),'supplemented',q.supplement IS NOT NULL,
       'executionState',q.execution_state,
       'context',q.usage_refs->'$.contextRequestIds','binding',CAST(q.binding_id AS CHAR),
       'failure',q.failure_code,'execution',q.execution_id IS NOT NULL,
       'dbstate',q.state,'time',q.created_at)
       FROM qry_request q WHERE q.source_id={source} AND q.id IN ({selected});
       SELECT JSON_OBJECT(
       'id',q.id,'node',m.node_code,'state',COALESCE(m.failure_code,IF(m.completed_at IS NULL,'PENDING','OK')),
       'ms',m.elapsed_ms,'input',m.input_tokens,'output',m.output_tokens,
       'revision',CAST(m.model_revision_id AS CHAR))
       FROM mdl_provider_call m JOIN qry_request q ON m.origin_id=q.id
       WHERE m.module_code='QUERY' AND q.source_id={source} AND q.id IN ({selected})"""
    for line in read_only(profile, sql):
        # 请求与模型台账由同一只读事务取得。
        evidence = json.loads(line)
        entry, case, command = by_id[evidence["id"]]
        if "node" in evidence:
            # 同一问数可调用多次模型，各次用量独立保留。
            entry["audit"].setdefault("calls", []).append(evidence)
        else:
            # 先移除对账专用字段，再比较。校验失败时也不保留平台原命令或另一条问题。
            question = evidence.pop("question")
            recorded = evidence.pop("command")
            actual = entry.get("row") or {}
            evidence["requestMatched"] = bool(
                command
                and command == recorded
                and question == case["question"]
                and evidence["conversation"] == actual.get("conversationId")
                and bool(evidence["inherited"]) == bool(case.get("previous"))
                and not evidence["supplemented"]
                and evidence["executionState"] == actual.get("executionState")
            )
            entry["audit"] = evidence
    return entries


def run(args, cases):
    """
    先冻结题库和文档签名，再验数据，最后执行。单独取证不会调用模型。
    """
    out = args.output
    out.mkdir(exist_ok=True, parents=True)
    # 离线准备不读取测试账号或任何生产配置。
    if args.action == "prepare":
        write(out / "cases.json", cases)
        (out / "fixture.sql").write_text(";\n".join(statements()) + ";\n", "utf8")
        return
    # 比较完整题面、依赖和标准答案，拒绝混用历史版本。
    if json.loads((out / "cases.json").read_text("utf8")) != cases:
        raise ValueError("当前生成器与已冻结题库不同，请使用独立目录")
    publications = json.loads((out / "publications.json").read_text("utf8"))
    # 定义题和混合题必须在每个行业都有可匹配的生效正文。
    for domain in {c["domain"] for c in cases}:
        # 缺少任一版本信息时无法独立验证交付来源。
        if not all(publications[domain].get(k) for k in ("binding", "revision", "body")):
            raise ValueError("须核实五份已发布文档及其实际正文")
    root = out / "receipts"
    # 仅在线运行才具备创建新问数的入口。
    if args.action == "run":
        # 同时检查测试命名和后续接口返回的来源身份。
        if not re.fullmatch(r"跨域实测300-[\w-]+", args.name):
            raise ValueError("仅允许明确命名的隔离合成数据源")
        api = Session(args.url)
        write(out / "verified-oracles.json", verify_business(args.business, cases))
        api(
            "/auth/login",
            dict(username=args.user, password=args.password_file.read_text("utf8").strip()),
        )
        try:
            # 核对源的身份和名称，再预热并发共用的会话。
            api("/auth/csrf")
            # 确认当前合成用户能看到指定源，不自动选择默认源。
            if not any(
                s["id"] == args.source and s["name"] == args.name for s in api("/query/sources")
            ):
                raise ValueError("合成数据源不在当前问数授权范围")
            execute(api, cases, args.source, root, workers=args.workers, selected=args.only)
        finally:
            api("/auth/logout", {})
    else:
        # 校验现有回执归属，不允许取证时重写来源。
        if json.loads((root / "manifest.json").read_text("utf8")) != manifest(cases, args.source):
            raise ValueError("回执和数据源不匹配")
    receipts = collect(args.platform, root, args.source, cases)
    write(out / "receipts.json", receipts)
    rows = grade(cases, receipts, publications)
    write(out / "grades.json", rows)
    write(out / "summary.json", summarize(rows, receipts))
    scored = [row for row in rows if not row["setup"]]
    print("通过", sum(row["passed"] for row in scored), "/", len(scored))
    # 完整报告已经写出，任何失败仍应阻断通过结论。
    if not all(row["passed"] for row in rows):
        raise SystemExit(1)


def main():
    """
    生成题库、在线实跑和仅取证三种方式均使用当前版本的固定模板。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(required=True, dest="action")
    # 三个子命令显式区分离线准备、实跑和已有回执复核。
    for name in ("prepare", "run", "collect"):
        cmd = actions.add_parser(name)
        cmd.add_argument("output", type=Path)
        # 离线准备无需访问平台数据库。
        if name != "prepare":
            cmd.add_argument("--source", required=True)
            cmd.add_argument("--platform", required=True, type=Path)
        # 读取已有台账不需要登录或触发模型调用。
        if name == "run":
            # 在线运行必须显式指定目标和独立测试用户。
            for key in ("url", "name", "user"):
                cmd.add_argument("--" + key, required=True)
            cmd.add_argument("--password-file", type=Path, required=True)
            cmd.add_argument("--business", type=Path, required=True)
            cmd.add_argument("--workers", type=int, default=4)
            cmd.add_argument("--only", nargs="+")
    run(parser.parse_args(), generate())


# 导入工具函数时不会执行在线操作。
if __name__ == "__main__":
    main()
