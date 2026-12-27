"""
离线验证题量、标准查询、判分反例、续跑和费用缺项。禁止发出网络请求。
"""

import json
import tempfile
import unittest
import uuid
from collections import Counter
from copy import deepcopy
from pathlib import Path
from unittest.mock import Mock, patch

import evaluate
from fixtures import memory_source
from grade import grade
from metrics import summarize, usage
from runner import execute
from suite import generate


class BenchmarkTests(unittest.TestCase):
    """
    只使用内存合成库和临时目录，主动制造错误回执验证失败分支。
    """

    @classmethod
    def setUpClass(cls):
        """
        全套测试复用相同的离线问题和正式发布标识。
        """
        cls.cases = generate()
        cls.case = cls.cases[0]
        cls.docs = {"R": {"binding": "1", "revision": "2", "body": "原文"}}

    def receipt(self):
        """
        固定一个有效的数值交付作为对照，变异时完全复制，避免测试互相影响。
        """
        spec = self.case["expect"]

        def field(name):
            """
            按当前基准行构造物理列身份。
            """
            return {"table": spec["table"], "column": name}

        plan = dict(
            metric=spec["metric"],
            operation=spec["op"],
            fields=[field(spec["field"])],
            filters=[dict(field=field(k), value=v) for k, v in spec["filters"].items()],
            time=dict(field=field(spec["dayField"]), start=spec["begin"], end=spec["end"]),
        )
        row = dict(
            id="q",
            state="RESULT_DELIVERED",
            executionState="SUCCEEDED",
            result=dict(unit=spec["unit"], rows=deepcopy(spec["rows"]), truncated=False),
            evidence={"revisionId": "2"},
            sql=f"SELECT SUM({spec['field']}) FROM {spec['table']} WHERE k=?",
        )
        audit = dict(
            id="q",
            dbstate=row["state"],
            execution=True,
            binding="1",
            plan=plan,
            calls=[dict(id="q", node="sql-semantic-check", state="OK")],
        )
        return dict(request="q", key=self.case["id"], start=1, end=4, row=row, audit=audit)

    def test_frozen_suite(self):
        """
        五个行业和追问各五十题，前置轮不参与分数。
        """
        scored = [c for c in self.cases if not c.get("setup")]
        self.assertEqual(len(self.cases), 310)
        self.assertEqual(len({c["id"] for c in self.cases}), 310)
        self.assertEqual(list(Counter(c["group"] for c in scored).values()), [50] * 6)
        self.assertEqual(sum("sql" in c["expect"] for c in self.cases), 280)
        self.assertEqual(sum("previous" in c for c in scored), 50)
        self.assertEqual(self.cases, generate())
        self.assertTrue(
            all(c["expect"].get("rows") for c in scored if c["mode"] in ("DATA", "MIXED"))
        )

    def test_fixture_contains_counterexamples(self):
        """
        缺少业务范围或去重时必须能由真实数据发现错误。
        """
        source = memory_source()
        # 临时库即使断言失败也要关闭。
        try:
            # 每个领域都必须有能识别遗漏固定筛选的反例。
            for case in self.cases:
                spec = case["expect"]
                # 单日问题足以隔离固定筛选的影响。
                if case["family"] != "单日":
                    continue
                sql = f"SELECT SUM({spec['field']}) FROM {spec['table']} WHERE {spec['dayField']}=?"
                actual = source.execute(sql, (spec["begin"],)).fetchone()[0]
                self.assertNotEqual(str(actual), spec["rows"][0][0])
            self.assertEqual(source.execute("PRAGMA query_only").fetchone(), (1,))
        finally:
            source.close()

    def test_mysql_disagreement_stops_the_run(self):
        """
        独立数据库未返回匹配结果时禁止继续。
        """
        # 模拟只读库与本机独立预期不符的结果。
        with patch("evaluate.read_only", return_value=["BEGIN_R01", "999999"]):
            # 不允许靠修改预期继续执行。
            with self.assertRaises(ValueError):
                evaluate.verify_business(None, [self.case])

    def test_accepted_then_changed(self):
        """
        数值恰好相同，也必须拒绝日期、指标、单位或固定条件错配。
        """
        key = self.case["id"]
        baseline = self.receipt()
        self.assertTrue(grade([self.case], {key: baseline}, self.docs)[0]["passed"])
        # 每次只修改一项证据以隔离失败原因。
        for path, value in (
            (("request",), "other"),
            (("row", "result", "unit"), "其他"),
            (("row", "result", "rows"), [["0"]]),
            (("row", "result", "truncated"), True),
            (("audit", "plan", "time", "end"), "2026-11-17"),
            (("audit", "plan", "filters"), []),
            (("audit", "plan", "metric"), "未知"),
            (("row", "sql"), "SELECT 0"),
            (("audit", "execution"), False),
            (("row", "evidence", "revisionId"), "1"),
            (("audit", "calls"), []),
        ):
            sample = deepcopy(baseline)
            parent = sample
            # 严格定位待修改的嵌套证据路径。
            for name in path[:-1]:
                parent = parent[name]
            parent[path[-1]] = value
            # 确认每一种错误都能独立被判分器检出。
            with self.subTest(path=path):
                self.assertFalse(grade([self.case], {key: sample}, self.docs)[0]["passed"])
        follow = dict(self.case, previous="other")
        self.assertIn("前文引用不符", grade([follow], {key: baseline}, self.docs)[0]["errors"])

    def test_wrong_answer_cannot_pass_as_clarification(self):
        """
        缺少的年月必须被问到，澄清不能提交 SQL。
        """
        wait = next(c for c in self.cases if c["family"] == "日期澄清")
        sample = dict(
            key=wait["id"],
            request="x",
            row=dict(
                id="x",
                state="WAITING",
                executionState="NOT_SUBMITTED",
                clarification="请补充年月。",
            ),
            audit=dict(id="x", dbstate="WAITING", execution=False),
        )

        def check():
            """
            每次用变更后的证据重新判分。
            """
            return grade([wait], {wait["id"]: sample}, self.docs)[0]

        self.assertTrue(check()["passed"])
        sample["row"]["clarification"] = "需要哪个指标？"
        self.assertFalse(check()["passed"])
        sample["audit"]["execution"] = True
        self.assertIn("不应执行", check()["errors"])

    def test_resume_preserves_commands_and_context(self):
        """
        网络丢包后只回查原键，重复运行不提交第二次，后续轮严格沿用原会话。
        """
        questions = [self.case, dict(self.case, id="X2", previous=self.case["id"])]
        accepted = {}
        posts = []
        conversation = str(uuid.uuid4())

        def api(path, body=None, command=None):
            # 服务端已受理但模拟网络未能返回受理单。
            if body is not None:
                posts.append(body)
                accepted[command] = str(uuid.uuid4())
                raise TimeoutError
            # 只有相同命令才能取得原先的受理单。
            if "receipt?" in path:
                return {"id": accepted[command]}
            return {"id": path.split("/")[-1], "conversationId": conversation, "state": "WAITING"}

        # 重建调度时保留同一临时回执目录。
        with tempfile.TemporaryDirectory() as root:
            execute(api, questions, "2", root, selected=["X2"])
            execute(api, questions, "2", root)
            self.assertEqual(len(posts), 2)
            self.assertEqual(set(posts[0]), {"question", "sourceId", "inheritContext"})
            self.assertEqual(posts[1]["previousId"], next(iter(accepted.values())))
            self.assertEqual(posts[1]["conversationId"], conversation)
            # 同一运行不能切换到另一数据源。
            with self.assertRaises(ValueError):
                execute(api, questions, "3", root)
            # 相同来源也不能复用不同的题库。
            with self.assertRaises(ValueError):
                execute(api, questions[:1], "2", root)

    def test_unconfirmed_parent_is_not_resent(self):
        """
        命令状态不明时保留缺项，子轮也不能独立发送。
        """
        cases = [self.case, dict(self.case, id="X2", previous=self.case["id"])]
        api = Mock(return_value=None)
        # 模拟进程恢复后仍查不到命令的状态。
        with tempfile.TemporaryDirectory() as root:
            execute(api, cases, "3", root)
            execute(api, cases, "3", root)
            self.assertEqual(sum(c.args[0] == "/query/requests" for c in api.call_args_list), 1)
            self.assertFalse((Path(root) / "X2.json").exists())
        report = summarize(grade(cases, {}, {}), {})
        self.assertEqual(report["scored"]["passed"], 0)
        self.assertEqual(report["scored"]["total"], 2)

    def test_origin_and_audit_are_constrained(self):
        """
        所有连接保持回环，单号和来源不经外部文本插值，汇总时剔除命令号。
        """
        # 地址检查不允许凭据或非回环目标。
        for url in (
            "https://127.0.0.1:1",
            "http://127.0.0.1:4/route",
            "http://host:80",
            "http://a@127.0.0.1:1",
        ):
            # 必须在创建网络连接前失败。
            with self.assertRaises(ValueError):
                evaluate.loopback_port(url)
        self.assertEqual(evaluate.loopback_port("http://127.0.0.1:18240"), 18240)
        # 只组装本测试的临时受理证据。
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            request = str(uuid.uuid4())
            item = {
                "key": self.case["id"],
                "request": request,
                "command": "discard",
                "row": {"conversationId": "test", "executionState": "SUCCEEDED"},
            }
            (root / (item["key"] + ".json")).write_text(json.dumps(item), "utf8")
            # 非规范编号不得进入只读查询。
            with self.assertRaises(ValueError):
                evaluate.collect(None, root, "2.1", [self.case])
            # 请求编号相同仍须核对真实问题、会话、原命令及是否另有补答。
            audit = dict(
                id=request,
                question=self.case["question"],
                command="discard",
                conversation="test",
                inherited=0,
                supplemented=0,
                executionState="SUCCEEDED",
            )
            rows = [json.dumps(audit), json.dumps(dict(id=request, node="intent"))]
            # 核对实际取证范围，不触达真实库。
            with patch("evaluate.read_only", return_value=rows) as read:
                captured = evaluate.collect(None, root, "2", [self.case])[item["key"]]
                self.assertIn(request, read.call_args.args[1])
                self.assertNotIn("command", captured)
                self.assertNotIn("discard", json.dumps(captured))
                self.assertTrue(captured["audit"]["requestMatched"])
                self.assertEqual(captured["audit"]["calls"][0]["node"], "intent")
            for change in (
                dict(question="另一道题"),
                dict(command="another"),
                dict(conversation="other"),
                dict(inherited=1),
                dict(supplemented=1),
                dict(executionState="NOT_SUBMITTED"),
            ):
                # 不用业务得分掩盖错配，即便是相同结果也要明确标记。
                with patch("evaluate.read_only", return_value=[json.dumps(audit | change)]):
                    row = evaluate.collect(None, root, "2", [self.case])[item["key"]]
                    self.assertFalse(row["audit"]["requestMatched"])
                    self.assertIn(
                        "台账缺失或不一致",
                        grade([self.case], {item["key"]: row}, self.docs)[0]["errors"],
                    )

    def test_cost_requires_prices_and_receipts(self):
        """
        缺少重排计量时不能报告为已知总费用。
        """
        calls = [dict(state="OK", revision="17", input=100000, output=20000)]
        rates = {"17": dict(input="1", output="2")}
        self.assertIsNone(usage(calls, {})["estimate"])
        self.assertEqual(usage(calls, rates)["estimate"], "0.14")
        self.assertIsNone(usage([*calls, dict(state="OK", revision="17")], rates)["estimate"])


# 本地独立运行时沿用标准库测试框架。
if __name__ == "__main__":
    unittest.main()
