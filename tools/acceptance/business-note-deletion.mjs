import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';

import { IdentityFixture } from './iam-fixtures.mjs';

// 只操作此次 B 批创建并留作历史附件验收的合成资料。
const [evidencePath, reportPath] = process.argv.slice(2);
assert.ok(evidencePath && reportPath, '请提供独立 B 批报告和本次删除报告路径');
const receipt = JSON.parse(await readFile(evidencePath, 'utf8'));
const runtime = process.env.DATAOCEAN_ACCEPTANCE_URL;
assert.match(runtime ?? '', /^http:\/\/127\.0\.0\.1:\d+$/, '请显式指定本机隔离 Java 服务');
assert.equal(receipt.runtime, runtime, 'B 批报告属于其他服务');
const prefix = /^dataocean_access_(b[a-z0-9]{3,19})$/.exec(receipt.syntheticSchema ?? '')?.[1];
assert.ok(prefix, 'B 批报告缺少合成来源前缀');
const source = receipt.sources?.[1];
const id = receipt.noteId;
assert.match(source ?? '', /^\d+$/, 'B 批报告缺少第二个合成数据源');
assert.match(id ?? '', /^\d+$/, 'B 批报告缺少合成资料编号');

const { admin } = await new IdentityFixture().start(process.env.DATAOCEAN_B_ADMIN_PASSWORD);
const notePath = '/business-notes/' + id;
const current = await admin.ok(notePath);
const historical = await admin.ok(notePath + '?revision=1');
// 删除前重新核实当前身份、合成来源和两份历史修订。
assert.equal(current.note.id, id);
assert.equal(current.note.sourceId, source);
assert.equal(current.note.sourceName, `${prefix} 分析验收源`);
assert.equal(current.note.title, `${prefix} 商品业务说明`);
assert.equal(current.note.state, 'ACTIVE');
assert.equal(current.note.referenceCount, 0);
assert.equal(current.content.revision, 2);
assert.equal(current.content.attachments.length, 0);
assert.equal(historical.content.revision, 1);
assert.equal(historical.content.attachments.length, 1);
const [attachment] = historical.content.attachments;
assert.equal(attachment.name, 'fixture.txt');
assert.match(attachment.id, /^\d+$/);

const download = `${notePath}/revisions/1/files/${attachment.id}`;
const file = await fetch(runtime + '/api/v1' + download, {
  headers: { Cookie: [...admin.cookies].map(([key, value]) => key + '=' + value).join('; ') },
  signal: AbortSignal.timeout(10000),
  redirect: 'error',
});
assert.equal(file.status, 200, '永久删除前须确认历史原件可读');
const bytes = Buffer.from(await file.arrayBuffer());
assert.deepEqual(bytes, Buffer.from('合成说明原件\n'));
assert.equal(bytes.length, attachment.byteSize);
const report = {
  noteId: id,
  sourceId: source,
  attachmentId: attachment.id,
  before: {
    revision: 1,
    download: file.status,
    bytes: bytes.length,
    sha256: createHash('sha256').update(bytes).digest('hex'),
  },
  after: {},
};
// 永久删除前保留原件证据，并拒绝覆盖输入报告或已有证据。
await writeFile(reportPath, JSON.stringify(report, null, 2) + '\n', { flag: 'wx' });

// 使用产品已有核对和防重命令提交永久删除。
const removal = {
  action: 'DELETE',
  expectedVersion: current.note.version,
  reason: '合成附件删除验收',
};
const preview = await admin.ok(notePath + '/state-preview', { method: 'POST', body: removal });
assert.ok(preview.reviewToken);
const result = await admin.ok(notePath + '/state', {
  method: 'POST',
  command: crypto.randomUUID(),
  body: { ...removal, reviewToken: preview.reviewToken },
});
assert.equal(result.targetId, id);

// 历史正文和旧下载地址都要验证应用已拒绝继续访问。
for (const [name, path] of [
  ['current', notePath],
  ['revision', notePath + '?revision=1'],
  ['download', download],
]) {
  report.after[name] = (await admin.request(path)).status;
}
await writeFile(reportPath, JSON.stringify(report, null, 2) + '\n');
for (const [name, status] of Object.entries(report.after)) {
  // 保存真实状态后再报告失败，便于复查永久删除结果。
  assert.equal(status, 404, name + ' 在删除后仍可读');
}
console.log('应用永久删除验收通过，旧详情、历史修订和原件下载均为 404。');
