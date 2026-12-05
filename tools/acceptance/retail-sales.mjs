import assert from "node:assert/strict";
import { readFile, writeFile } from "node:fs/promises";
import { setTimeout as wait } from "node:timers/promises";

import { IdentityClient } from "./iam-client.mjs";

/**
 * 对已发布的隔离零售来源执行真实问数。预期由独立源端只读 SQL 取得。
 */
const [
  origin,
  sourceId,
  username,
  oraclePath,
  reportPath,
  expectedSourceName = "零售销量销售额回归库",
] = process.argv.slice(2);
assert.ok(
  origin && sourceId && username && oraclePath && reportPath,
  "用法：node tools/acceptance/retail-sales.mjs <本机接口> <来源编号> <用户> <oracle.tsv> <report.json> [合成来源名称]",
);
const address = new URL(origin);
assert.equal(address.protocol, "http:");
assert.ok(
  ["localhost", "127.0.0.1"].includes(address.hostname),
  "只允许隔离的本机验收环境",
);
const password = process.env.DATAOCEAN_RETAIL_ACCEPTANCE_PASSWORD;
assert.ok(password, "通过当前进程提供验收账号口令");

const sourceResults = (await readFile(oraclePath, "utf8"))
  .split(/\r?\n/)
  .map((line) => line.split("\t"));
const oracle = sourceResults.filter(([day]) => /^2026-11-2[01]$/.test(day));
assert.deepEqual(
  oracle.map(([day]) => day),
  ["2026-11-20", "2026-11-21"],
);
const membership = sourceResults.find(([method]) => method === "membership");
const directJoin = sourceResults.find(([method]) => method === "direct_join");
assert.ok(membership && directJoin);
assert.ok(
  Number(directJoin[1]) > Number(membership[1]),
  "标签反例必须真实放大流水行数",
);
assert.ok(
  Number(directJoin[3]) > Number(membership[3]),
  "标签反例必须真实放大金额",
);

const actor = new IdentityClient(address.origin);
await actor.login(username, password);
const sources = await actor.ok("/query/sources");
assert.ok(
  sources.some(
    (source) =>
      source.id === sourceId && source.name === expectedSourceName,
  ),
  "未找到指定名称的隔离验收来源",
);
const active = new Set([
  "SUBMITTED",
  "QUEUED",
  "RETRIEVING",
  "GENERATING",
  "CHECKING",
  "EXECUTING",
  "FINALIZING",
]);
const category = "品类名称等于配件，入账状态等于已入账。";
const productCategory = "商品品类等于配件，入账状态等于已入账。";
const promotion = "标签组等于促销，入账状态等于已入账。";
const cases = [
  {
    key: "netQuantity",
    question: "2026-11-20 的净销量是多少件？" + category,
    unit: "件",
    values: [[oracle[0][1]]],
  },
  {
    key: "netAmount",
    question: "2026-11-20 的净销售额是多少元？" + category,
    unit: "元",
    values: [[oracle[0][2]]],
  },
  {
    key: "dailyQuantity",
    question: "2026-11-20 至 2026-11-21 每天的净销量是多少件？" + category,
    unit: "件",
    values: oracle.map((row) => [row[0], row[1]]),
  },
  {
    key: "dailyAmount",
    question: "2026-11-20 至 2026-11-21 每天的净销售额是多少元？" + category,
    unit: "元",
    values: oracle.map((row) => [row[0], row[2]]),
  },
  {
    key: "distinctProducts",
    question: "2026-11-20 有已入账销售的商品种数是多少？" + category,
    unit: "种",
    values: [[oracle[0][5]]],
  },
  { key: "fanout", question: "2026-11-20 的净销售额是多少元？" + promotion },
  // 等标准说法交付后再发同义问法，避免等价在途执行按平台防重规则拒绝。
  {
    key: "productCategoryQuantity",
    question: "2026-11-20 的净销量是多少件？" + productCategory,
    unit: "件",
    values: [[oracle[0][1]]],
  },
  {
    key: "productCategoryAmount",
    question: "2026-11-20 的净销售额是多少元？" + productCategory,
    unit: "元",
    values: [[oracle[0][2]]],
  },
];

/**
 * 逐轮保存已核权的结果与 SQL 模板。失败也保留可复查的问数编号和实际终态。
 */
async function run(test) {
  const start = Date.now();
  const receipt = await actor.ok(
    "/query/requests",
    {
      method: "POST",
      command: crypto.randomUUID(),
      body: { sourceId, question: test.question, inheritContext: false },
    },
    202,
  );
  let snapshot;
  do {
    // 完整问题若要求澄清，保留实际状态作为回归失败。
    snapshot = await actor.ok("/query/requests/" + receipt.id);
    if (!active.has(snapshot.state)) break;
    await wait(1200);
  } while (Date.now() - start < 150000);
  const actual = {
    ...test,
    id: receipt.id,
    conversationId: snapshot.conversationId,
    elapsedMs: Date.now() - start,
    state: snapshot.state,
    executionState: snapshot.executionState,
    failureDetail: snapshot.failureDetail,
    clarification: snapshot.clarification,
    supplement: snapshot.supplement,
    result: snapshot.result,
    evidence: snapshot.evidence,
    sql: snapshot.sql,
    executedAt: snapshot.executedAt,
    explanation: snapshot.explanation?.status,
  };
  try {
    if (test.values) {
      // 正向题直接交付，同一维度的说法不能靠追加条件掩盖澄清。
      assert.equal(snapshot.state, "RESULT_DELIVERED");
      assert.equal(snapshot.executionState, "SUCCEEDED");
      assert.equal(snapshot.clarification, null);
      assert.equal(snapshot.supplement, null);
      assert.equal(snapshot.result.unit, test.unit);
      const lastColumn = test.values[0].length - 1;
      assert.deepEqual(
        snapshot.result.rows.map((row) =>
          row.map((value, column) =>
            column === lastColumn && value !== null ? Number(value) : value,
          ),
        ),
        test.values.map((row) =>
          row.map((value, column) =>
            column === lastColumn ? Number(value) : value,
          ),
        ),
      );
      assert.match(snapshot.sql, /retail_sale_entry/iu);
      assert.match(snapshot.sql, /retail_product/iu);
      assert.match(snapshot.sql, /category_name/iu);
      assert.match(snapshot.sql, /posting_state/iu);
      if (test.key === "distinctProducts") {
        // 商品种数按商品主键去重，保留真实关联后的统计粒度。
        assert.match(snapshot.sql, /COUNT\s*\(\s*DISTINCT/iu);
      }
      assert.ok(snapshot.evidence?.revisionId);
    } else {
      // 现有编译器不能证明标签侧唯一时，必须在业务 SQL 派发前收口。
      assert.equal(snapshot.executionState, "NOT_SUBMITTED");
      assert.equal(snapshot.state, "KNOWLEDGE_INSUFFICIENT");
      assert.equal(snapshot.result, null);
      assert.equal(snapshot.executedAt, null);
    }
    actual.passed = true;
  } catch (error) {
    // 保留实际终态和失败断言，便于区分澄清、拒绝和对账不一致。
    actual.passed = false;
    actual.assertion = error.message;
  }
  return actual;
}

// 每个问题完成后再发下一题，同义问法都有独立问数编号和执行回执。
const report = {
  sourceId,
  sourceName: expectedSourceName,
  oracle: { days: oracle, membership, directJoin },
  rounds: [],
};
for (const test of cases) {
  try {
    // 逐笔保存经权威 API 回读的结果。
    report.rounds.push(await run(test));
  } catch (error) {
    // 单轮接口失败也保留证据并核对剩余场景。
    report.rounds.push({ key: test.key, passed: false, error: error.message });
  }
  await writeFile(reportPath, JSON.stringify(report, null, 2) + "\n");
}
for (const row of report.rounds) {
  console.log(
    row.key,
    row.passed ? "通过" : "失败",
    row.state ?? "",
    row.executionState ?? "",
    row.id ?? "",
  );
}
// 对账一致后，再核对两种说法确实使用同一字段、条件和已发布依据。
for (const [name, alias] of [
  ["netQuantity", "productCategoryQuantity"],
  ["netAmount", "productCategoryAmount"],
]) {
  const normal = report.rounds.find((row) => row.key === name);
  const alternative = report.rounds.find((row) => row.key === alias);
  if (normal.passed && alternative.passed) {
    assert.equal(
      alternative.sql,
      normal.sql,
      alias + " 执行 SQL 与标准说法不同",
    );
    assert.equal(alternative.evidence.revisionId, normal.evidence.revisionId);
  }
}
assert.ok(
  report.rounds.every((row) => row.passed),
  "存在未通过的真实问数场景，请核对逐轮报告",
);
