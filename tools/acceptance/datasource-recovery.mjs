import assert from "node:assert/strict";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { IdentityClient } from "./iam-client.mjs";

// 限定独立本机验收环境，只处理当次创建的合成来源。
const {
  DATAOCEAN_ACCEPTANCE_URL: base,
  DATAOCEAN_SOURCE_DATABASE: databaseName,
  DATAOCEAN_SOURCE_ACCOUNT: account,
  DATAOCEAN_SOURCE_PASSWORD: password,
  DATAOCEAN_SOURCE_NEXT_ACCOUNT: nextAccount,
  DATAOCEAN_SOURCE_NEXT_PASSWORD: nextPassword,
  DATAOCEAN_SOURCE_REPORT_DIR: directory,
} = process.env;
assert.match(base ?? "", /^http:\/\/127\.0\.0\.1:\d+$/);
assert.ok(
  databaseName &&
    account &&
    password &&
    nextAccount &&
    nextPassword &&
    directory,
);
const admin = new IdentityClient(base);
const login = (
  await readFile(
    new URL(
      "../../backend/src/main/resources/development/initial-password.txt",
      import.meta.url,
    ),
    "utf8",
  )
).trimEnd();
const run = "rec" + Date.now().toString(36);
await admin.login("admin", login);
const configuration = {
  name: run + " 采集恢复",
  purpose: "观测检验",
  databaseType: "MYSQL",
  host: "127.0.0.1",
  port: Number(process.env.DATAOCEAN_SOURCE_PORT),
  databaseName,
  account,
  schemas: [],
};
const runtimePolicy = {
  maxConnections: 4,
  collectionConcurrency: 2,
  retryLimit: 1,
  taskTimeoutSeconds: 180,
  queryTimeoutSeconds: 15,
  rowLimit: 1000,
  syncHours: 24,
  windowStart: "02:00",
  windowEnd: "05:00",
};

/**
 * 对同一操作的重试显式保留防重编号，异常不打印含凭据的请求结构。
 */
async function post(path, body, status = 200, command = crypto.randomUUID()) {
  return admin.ok(path, { method: "POST", body, command }, status);
}

/**
 * 先核对草稿，随后按保存的连接做启用检查。
 */
async function add() {
  const proposal = {
    configuration,
    runtimePolicy,
    targetLifecycle: "DRAFT",
    credentialProvided: true,
  };
  const review = await post("/datasources/impact-preview", { proposal });
  const body = { proposal, password, reviewToken: review.reviewToken };
  const key = crypto.randomUUID();
  const created = await post("/datasources", body, 201, key);
  assert.equal(
    (await post("/datasources", body, 201, key)).targetId,
    created.targetId,
  );
  const path = "/datasources/" + created.targetId;
  let draft = await admin.ok(path);
  // 草稿内允许更换凭据，启用后同一操作只能走凭据切换流程。
  const replacement = {
    configuration: draft.configuration,
    runtimePolicy: draft.runtimePolicy,
    credentialProvided: true,
    checkId: null,
  };
  const checkDraft = await post(path + "/impact-preview", {
    action: "UPDATE_CONFIG",
    proposal: replacement,
    expectedVersion: draft.source.version,
  });
  await admin.ok(path + "/configuration", {
    method: "PUT",
    command: crypto.randomUUID(),
    body: {
      ...replacement,
      password,
      expectedVersion: draft.source.version,
      reviewToken: checkDraft.reviewToken,
    },
  });
  draft = await admin.ok(path);
  assert.equal(draft.source.lifecycle, "DRAFT");
  assert.equal(draft.credentialConfigured, true);
  assert.ok(!JSON.stringify(draft).includes(password));
  const command = crypto.randomUUID();
  const check = {
    configuration: draft.configuration,
    runtimePolicy: draft.runtimePolicy,
    expectedVersion: draft.source.version,
  };
  const verified = await post(path + "/connection-checks", check, 201, command);
  assert.equal(verified.canEnable, true);
  assert.equal(
    (await post(path + "/connection-checks", check, 201, command)).checkId,
    verified.checkId,
  );
  assert.equal(
    (await admin.ok("/datasources/connection-checks/" + verified.checkId))
      .canEnable,
    true,
  );
  const preview = await post(path + "/impact-preview", {
    action: "ENABLE",
    expectedVersion: draft.source.version,
    proposal: { checkId: verified.checkId },
  });
  await post(path + "/enable", {
    expectedVersion: draft.source.version,
    checkId: verified.checkId,
    reviewToken: preview.reviewToken,
  });
  assert.equal((await admin.ok(path)).source.lifecycle, "ENABLED");
  const active = await admin.ok(path);
  for (const change of [
    replacement,
    {
      ...replacement,
      credentialProvided: false,
      configuration: { ...replacement.configuration, databaseName: "another" },
    },
  ]) {
    const rejected = await admin.request(path + "/impact-preview", {
      method: "POST",
      body: {
        action: "UPDATE_CONFIG",
        proposal: change,
        expectedVersion: active.source.version,
      },
    });
    assert.equal(rejected.status, 409);
  }
  return created.targetId;
}

const id = await add();
const path = "/datasources/" + id;
console.log("PASS 草稿防重、已存凭据测试和启用", id);
await mkdir(directory, { recursive: true });
await writeFile(directory + "/source.json", JSON.stringify({ id, run }) + "\n");

/**
 * 只对本轮来源的当前修订办理操作，校验前后核对内容一致。
 */
async function review(action, proposal) {
  const { source } = await admin.ok(path);
  const body = { action, proposal, expectedVersion: source.version };
  const checked = await post(path + "/impact-preview", body);
  return { ...body, reviewToken: checked.reviewToken };
}

/**
 * 有界等待持久化终态，失败不发起第二个操作。
 */
async function until(read, finished) {
  for (let index = 0; index < 90; index += 1) {
    const row = await read();
    if (finished(row)) return row;
    await new Promise((resolve) => setTimeout(resolve, 300));
  }
  throw new Error("原操作未在预算内收尾");
}

/**
 * 同一命令重投与任务重读应指向同一轮采集，不重建目录。
 */
async function collect(unconfirmed = 0) {
  const { expectedVersion, reviewToken } = await review("START_COLLECTION", {});
  const body = { expectedVersion, reviewToken };
  const command = crypto.randomUUID();
  const accepted = await post(path + "/collections", body, 202, command);
  const replay = await post(path + "/collections", body, 202, command);
  assert.equal(replay.taskId, accepted.taskId);
  const result = await until(
    () => admin.ok("/collection-tasks/" + accepted.taskId),
    (task) => !["QUEUED", "RUNNING"].includes(task.state),
  );
  assert.equal(result.state, "SUCCEEDED", result.content.failureCode);
  assert.equal(result.executionState, "STOPPED");
  const catalog = await admin.ok(path + "/catalog");
  assert.equal(catalog.currentSnapshotId, result.content.snapshotId);
  assert.ok(catalog.readableObjectCount > 0);
  assert.equal(
    result.content.collectedObjectCount,
    catalog.readableObjectCount + unconfirmed,
  );
  return { result, catalog };
}

const first = await collect();
assert.equal(first.result.content.analysis, "INITIAL_BASELINE");
const object = first.catalog.page.items.find(
  (item) => item.objectType === "TABLE",
);
assert.ok(object);
const item = await admin.ok(
  path +
    "/objects/" +
    object.objectId +
    "?snapshotId=" +
    first.catalog.currentSnapshotId,
);
assert.ok(item.columns.length > 0);
assert.equal(
  (await admin.ok(path + "/catalog-observations/" + object.observationId))
    .object.objectId,
  object.objectId,
);
const tasks = await admin.ok(path + "/collections?state=SUCCEEDED");
assert.equal(tasks.items[0].taskId, first.result.taskId);
assert.equal(
  (await admin.ok("/datasources?name=" + encodeURIComponent(run))).items[0].id,
  id,
);
assert.ok(
  (await admin.ok("/datasources/options?purpose=COLLECTIONS")).some(
    (row) => row.id === id,
  ),
);
assert.ok((await admin.ok("/datasources/contact-options")).total >= 1);
console.log("PASS 首次采集、原命令重投、历史目录、字段和来源选择");

const paused = await post(
  path + "/schedule/state",
  await review("PAUSE_SCHEDULE", { reason: "维护窗口" }),
);
assert.equal(paused.schedule.paused, true);
const resumed = await post(
  path + "/schedule/state",
  await review("RESUME_SCHEDULE", { reason: "恢复计划" }),
);
assert.equal(resumed.schedule.paused, false);
const edit = {
  configuration: { ...resumed.configuration, purpose: "更新观测说明" },
  runtimePolicy: { ...resumed.runtimePolicy, syncHours: 12 },
  credentialProvided: false,
  checkId: null,
};
const reviewed = await review("UPDATE_CONFIG", edit);
const updated = {
  ...edit,
  expectedVersion: reviewed.expectedVersion,
  reviewToken: reviewed.reviewToken,
};
await admin.ok(path + "/configuration", {
  method: "PUT",
  command: crypto.randomUUID(),
  body: updated,
});
assert.equal(
  (
    await admin.request(path + "/configuration", {
      method: "PUT",
      command: crypto.randomUUID(),
      body: updated,
    })
  ).status,
  409,
);
const saved = await admin.ok(path);
assert.equal(saved.configuration.purpose, edit.configuration.purpose);
assert.equal(saved.currentSnapshotId, first.catalog.currentSnapshotId);
console.log("PASS 暂停与恢复、更新配置、拒绝过期提交、保留成功目录");

const check = await post(
  path + "/connection-checks",
  {
    configuration: { ...saved.configuration, account: nextAccount },
    runtimePolicy: saved.runtimePolicy,
    expectedVersion: saved.source.version,
    password: nextPassword,
  },
  201,
);
assert.equal(check.canEnable, true);
const replacement = await review("REPLACE_CREDENTIAL", {
  account: nextAccount,
  credentialProvided: true,
  checkId: check.checkId,
});
const { action, ...request } = replacement;
const key = crypto.randomUUID();
const receipt = await post(
  path + "/credential-changes",
  { ...request, password: nextPassword },
  202,
  key,
);
const state = await until(
  () => admin.ok(path + "/credential-changes/by-command/" + key),
  (row) => ["APPLIED", "FAILED"].includes(row.state),
);
assert.equal(state.state, "APPLIED", state.failureCode);
assert.equal(state.changeId, receipt.changeId);
assert.equal(
  (await admin.ok(path + "/credential-changes/" + state.changeId)).state,
  "APPLIED",
);
assert.equal((await admin.ok(path)).configuration.account, nextAccount);
const reread = await collect();
assert.equal(reread.result.content.analysis, "NO_CHANGE");
assert.equal(
  reread.result.content.previousSuccessSnapshotId,
  first.catalog.currentSnapshotId,
);
const overview = await admin.ok("/datasources/overview?sourceId=" + id);
assert.equal(overview.total.succeeded, 2);
const details = await admin.ok(
  "/datasources/overview/details?sourceId=" +
    id +
    "&metric=SUCCEEDED&asOf=" +
    encodeURIComponent(overview.asOf),
);
assert.equal(details.total, 2);
console.log("PASS 凭据替换与原命令回读、跨修订采集对比、概览及原快照明细");

/**
 * 业务说明保留独立的原始修订。只撤下和清理本次新建的未引用样本。
 */
async function validateNote() {
  const title = run + " 采样准则";
  const form = (metadata) => {
    // 实际入口将结构化元数据作为 JSON 表单部分。
    const body = new FormData();
    body.set(
      "metadata",
      new Blob([JSON.stringify(metadata)], { type: "application/json" }),
    );
    return body;
  };
  const body = form({ sourceId: id, title, body: "核对采集时间" });
  const command = crypto.randomUUID();
  const note = await post("/business-notes", body, 200, command);
  assert.equal(
    (await post("/business-notes", body, 200, command)).targetId,
    note.targetId,
  );
  const uri = "/business-notes/" + note.targetId;
  const original = await admin.ok(uri);
  const edit = form({
    title,
    expectedVersion: original.note.version,
    body: "核对采集时间及站点",
    keptAttachmentIds: [],
  });
  await post(uri + "/revisions", edit);
  assert.equal(
    (
      await admin.request(uri + "/revisions", {
        method: "POST",
        body: edit,
        command: crypto.randomUUID(),
      })
    ).status,
    409,
  );
  assert.equal(
    (await admin.ok(uri + "?revision=1")).content.body,
    "核对采集时间",
  );
  assert.equal((await admin.ok(uri)).content.revision, 2);
  assert.equal(
    (await admin.ok("/business-notes?sourceId=" + id + "&keyword=" + run))
      .total,
    1,
  );
  for (const [action, state] of [
    ["WITHDRAW", "WITHDRAWN"],
    ["RESTORE", "ACTIVE"],
    ["DELETE", "DELETED"],
  ]) {
    // 每次重新核对当前修订，避免沿用上一动作的令牌。
    const current = await admin.ok(uri);
    assert.equal(current.note.title, title);
    assert.equal(current.note.referenceCount, 0);
    const proposal = {
      action,
      expectedVersion: current.note.version,
      reason: "合成验收生命周期",
    };
    const review = await post(uri + "/state-preview", proposal);
    await post(uri + "/state", {
      ...proposal,
      reviewToken: review.reviewToken,
    });
    const after = await admin.request(uri);
    if (state === "DELETED") {
      assert.equal(after.status, 404);
    } else {
      assert.equal(after.data.note.state, state);
      assert.equal(after.data.content.revision, 2);
    }
  }
  console.log("PASS 资料修订、拒绝覆盖、撤下、恢复和未引用样本删除");
}

/**
 * 仅在显式指定的本机合成库创建本轮专属验证视图，业务应用始终通过只读账户采集。
 */
async function validateStructure() {
  const container = process.env.DATAOCEAN_SYNTHETIC_MYSQL_CONTAINER;
  if (!container) return;
  assert.match(databaseName, /^do_fixture_[a-z0-9_]+$/);
  assert.match(container, /^[a-z0-9][a-z0-9_-]*$/);
  const name = run + "_sample";
  const { execFileSync } = await import("node:child_process");
  const query = (sql) =>
    execFileSync(
      "docker",
      [
        "exec",
        "-i",
        container,
        "sh",
        "-ec",
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --batch --skip-column-names ' +
          databaseName,
      ],
      { input: sql, encoding: "utf8", windowsHide: true },
    ).trim();
  assert.equal(query("SELECT DATABASE();"), databaseName);
  const inspect =
    "SELECT COUNT(*) FROM information_schema.views WHERE table_schema=DATABASE() AND table_name='" +
    name +
    "'";
  assert.equal(query(inspect), "0");
  query("CREATE VIEW " + name + " AS SELECT 1 AS sample_id");
  const added = await collect();
  const row = added.catalog.page.items.find((item) => item.objectName === name);
  assert.ok(row?.objectId);
  const changes = path + "/changes?objectId=" + row.objectId;
  assert.equal((await admin.ok(changes + "&changeType=OBJECT_ADDED")).total, 1);
  assert.equal(query(inspect), "1");
  query("ALTER VIEW " + name + " AS SELECT 1 AS sample_id, 2 AS sample_value");
  await collect();
  assert.equal((await admin.ok(changes + "&changeType=COLUMN_ADDED")).total, 1);
  // 只删除本轮刚建且核对过的模拟视图。
  assert.equal(query(inspect), "1");
  query("DROP VIEW " + name);
  await collect();
  const missing = await admin.ok(changes + "&changeType=ACCESS_LOST");
  assert.equal(missing.total, 1);
  const uri = path + "/changes/" + missing.items[0].changeId;
  const detail = await admin.ok(uri);
  assert.equal(detail.factState, "PENDING");
  const proposal = {
    decision: "REMOVED",
    evidence: "本次隔离试验视图已明确移除",
  };
  const input = { expectedVersion: detail.version, proposal };
  const preview = await post(uri + "/impact-preview", input);
  const decision = await post(uri + "/reviews", {
    ...input,
    reviewToken: preview.reviewToken,
  });
  assert.equal(decision.changeType, "OBJECT_REMOVED");
  assert.equal(decision.latestReview.decision, "REMOVED");
  assert.equal(
    (
      await admin.request(uri + "/impact-preview", {
        method: "POST",
        body: input,
      })
    ).status,
    409,
  );
  console.log(
    "PASS 新对象和新增列可精确回查、消失待核实、人工确认及陈旧版本拒绝",
  );
  // 再次出现的同名数据不能沿用已经移除的身份。先形成正常新基线，再模拟暂时失去可见性。
  assert.equal(query(inspect), "0");
  query("CREATE VIEW " + name + " AS SELECT 2 AS sample_id");
  const base = await collect();
  const prior = base.catalog.page.items.find(
    (item) => item.objectName === name,
  );
  assert.ok(prior?.objectId);
  assert.notEqual(prior.objectId, row.objectId);
  assert.equal(query(inspect), "1");
  query("DROP VIEW " + name);
  await collect();
  query("CREATE VIEW " + name + " AS SELECT 3 AS sample_id");
  // 同名重建仍被采集，但在身份核实前不属于可读目录。
  const uncertain = await collect(1);
  const unknown = uncertain.catalog.page.items.find(
    (item) => item.objectName === name,
  );
  assert.equal(unknown.objectId, null);
  assert.deepEqual(unknown.catalogStates, ["IDENTITY_UNCERTAIN"]);
  assert.ok(unknown.changeId);
  const original = path + "/changes/" + unknown.changeId;
  const old = await admin.ok(original);
  assert.equal(old.changeType, "IDENTITY_UNCERTAIN");
  // 未核实期间定义又变更，原核实记录必须失效，不能把旧结论套给新观察。
  query("ALTER VIEW " + name + " AS SELECT 3 AS sample_id, 1 AS revised");
  const latest = await collect(1);
  const successor = latest.catalog.page.items.find(
    (item) => item.objectName === name,
  );
  assert.notEqual(successor.changeId, unknown.changeId);
  assert.equal(
    (await admin.ok(original)).successorChangeId,
    successor.changeId,
  );
  const active = path + "/changes/" + successor.changeId;
  const pending = await admin.ok(active);
  const body = {
    expectedVersion: pending.version,
    proposal: { decision: "REBUILT", evidence: "合成视图按新定义重新创建" },
  };
  const checked = await post(active + "/impact-preview", body);
  const outcome = await post(active + "/reviews", {
    ...body,
    reviewToken: checked.reviewToken,
  });
  assert.equal(outcome.changeType, "OBJECT_REBUILT");
  assert.equal(outcome.factState, "CONFIRMED");
  assert.equal(query(inspect), "1");
  query("DROP VIEW " + name);
  console.log("PASS 同名重建和连续变化隔离旧身份，人工核实最新观察");
}

/**
 * 先排除请求参数错误，再验证禁用来源无法重新提交采集。
 */
for (const list of ["changes", "collections"]) {
  for (const query of [
    "fromDate=2026-02-31&toDate=2026-03-01",
    "fromDate=2026-12-02&toDate=2026-12-01",
    "fromDate=2026-12-01&toDate=2026-12-02&timeZone=Invalid%2FZone",
  ]) {
    const result = await admin.request(path + "/" + list + "?" + query);
    assert.equal(result.status, 400);
    assert.equal(result.code, 400001);
  }
}
await validateNote();
await validateStructure();
for (const [action, status] of [
  ["DISABLE_SOURCE", "DISABLED"],
  ["RESTORE_SOURCE", "ENABLED"],
  ["DISABLE_SOURCE", "DISABLED"],
  ["RETIRE_SOURCE", "RETIRED"],
]) {
  const row = await admin.ok(path);
  const proposal = { reason: "本轮验收状态变更" };
  if (action === "RESTORE_SOURCE") {
    // 恢复使用当前凭据重新验证连接。
    const test = await post(
      path + "/connection-checks",
      {
        configuration: row.configuration,
        runtimePolicy: row.runtimePolicy,
        expectedVersion: row.source.version,
      },
      201,
    );
    assert.ok(test.canEnable);
    proposal.checkId = test.checkId;
  }
  await post(path + "/lifecycle", await review(action, proposal));
  const changed = await admin.ok(path);
  assert.equal(changed.source.lifecycle, status);
  if (status === "RETIRED") assert.equal(changed.credentialConfigured, false);
  if (status === "DISABLED") {
    const result = await admin.request(path + "/impact-preview", {
      method: "POST",
      body: {
        action: "START_COLLECTION",
        expectedVersion: changed.source.version,
        proposal: {},
      },
    });
    assert.equal(result.status, 409);
  }
}
console.log("PASS 停用阻断、按当期凭据恢复和退役解除凭据");
