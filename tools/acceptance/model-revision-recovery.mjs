import assert from "node:assert/strict";
import { IdentityFixture } from "./iam-fixtures.mjs";

// 仅在本地隔离平台创建合成配置，不请求提供方，也不改动已分配节点。
assert.match(
  process.env.DATAOCEAN_ACCEPTANCE_URL ?? "",
  /^http:\/\/127\.0\.0\.1:\d+$/,
);
const { admin, prefix } = await new IdentityFixture().start();
const nodes = () => admin.ok("/models/nodes");
const available = (await nodes()).filter(
  (row) => row.connected && !row.modelId,
);
const vector = available.find((row) => row.capability === "EMBEDDING");
const generation = available.find((row) => row.capability === "GENERATION");
assert.ok(vector && generation, "此验收要求空闲的生成、向量节点");
const model = {
  name: prefix + "配置",
  protocol: "OPENAI_CHAT_COMPLETIONS",
  endpoint: "https://model.example.invalid/",
  modelName: "fixture",
  timeoutSeconds: 15,
};
const request = {
  method: "POST",
  body: { ...model, credential: crypto.randomUUID() },
};
const saved = await admin.ok("/models", request);
const uri = "/models/" + saved.id;
const current = async () =>
  (await admin.ok("/models?keyword=" + prefix)).items.find(
    (row) => row.id === saved.id,
  );
const write = (body) => ({ method: "PUT", body });
const state = (version, enabled) => write({ version, enabled });
const assign = (node, id) => write({ version: node.version, modelId: id });
const path = (node) => "/models/nodes/" + node.code;

try {
  assert.ok(!JSON.stringify(await current()).includes(request.body.credential));
  assert.ok(
    (await admin.ok("/models/options")).some((row) => row.id === saved.id),
  );
  assert.equal(
    (
      await admin.request(
        uri,
        write({
          ...model,
          version: saved.version,
          endpoint: "https://other.example.invalid/",
        }),
      )
    ).status,
    400,
  );
  assert.equal((await current()).revisionId, saved.revisionId);
  assert.equal(
    (await admin.request(path(vector), assign(vector, saved.id))).status,
    400,
  );
  await admin.ok(path(generation), assign(generation, saved.id));
  const assigned = (await nodes()).find((row) => row.code === generation.code);
  assert.equal(assigned.modelId, saved.id);
  assert.equal(
    (await admin.request(path(generation), assign(generation, null))).status,
    409,
  );
  // 更换能力前必须移除原绑定，不能让已有任务接入错误协议。
  assert.equal(
    (
      await admin.request(
        uri,
        write({
          ...model,
          version: saved.version,
          protocol: "OPENAI_EMBEDDINGS",
        }),
      )
    ).status,
    409,
  );

  await admin.ok(uri + "/state", state(saved.version, false));
  const disabled = await current();
  assert.equal(disabled.enabled, false);
  // 已停用模型留在目录供旧分配回看，但不能再次选择。
  assert.equal(
    (await admin.ok("/models/options")).find((row) => row.id === saved.id)
      .enabled,
    false,
  );
  assert.equal(
    (await admin.request(path(generation), assign(assigned, saved.id))).status,
    409,
  );
  assert.equal(
    (await nodes()).find((row) => row.code === generation.code).modelId,
    saved.id,
  );
  assert.equal(
    (await admin.request(uri + "/state", state(saved.version, true))).status,
    409,
  );
  await admin.ok(uri + "/state", state(disabled.version, true));
  const enabled = await current();
  assert.equal(enabled.revisionId, saved.revisionId);
  assert.equal(enabled.enabled, true);
  const updated = await admin.ok(
    uri,
    write({ ...model, version: enabled.version, timeoutSeconds: 20 }),
  );
  assert.notEqual(updated.revisionId, saved.revisionId);
  assert.equal(updated.revision, 2);
  assert.equal(
    await admin.ok(uri + "/connection-tests/" + updated.revisionId),
    null,
  );
  console.log("PASS 配置脱敏、能力冲突、并发版本拒绝、停用恢复和独立修订");
} finally {
  // 只清理本测试创建的绑定，若其他操作已经切换则保留其新选择。
  const bound = (await nodes()).find((row) => row.code === generation.code);
  if (bound?.modelId === saved.id)
    await admin.ok(path(bound), assign(bound, null));
  const modelState = await current();
  if (modelState.enabled)
    await admin.ok(uri + "/state", state(modelState.version, false));
}
