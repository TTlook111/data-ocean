import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { IdentityFixture } from './iam-fixtures.mjs';

/**
 * 使用当前机器核验过的 Docker 入口，只在指定容器内执行合成库初始化。
 */
function initializeSource(container, command, sql) {
  const distribution = process.env.DATAOCEAN_B_DOCKER_DISTRO;
  const docker = ['exec', '-i', container, ...command];
  const setup = distribution
    ? spawnSync('wsl.exe', ['-d', distribution, '--exec', 'docker', ...docker], {
        input: sql, encoding: 'utf8',
      })
    : spawnSync('docker', docker, { input: sql, encoding: 'utf8' });
  // 原始错误可能包含合成账号凭据，只报告初始化是否成功。
  assert.equal(setup.status, 0, '独立合成源初始化失败');
}

/**
 * 在本机已核验的测试服务中准备独立的合成库和专用只读账号。
 */
function prepareSource(prefix, databaseType) {
  assert.match(prefix, /^[a-z0-9]{4,20}$/);
  const name = `dataocean_access_${prefix}`;
  const user = `ro_${prefix}`;
  const password = `Fixture${crypto.randomUUID().replaceAll('-', '')}!`;
  if (databaseType === 'MYSQL') {
    // MySQL 只授予合成库内的元数据与读取能力。
    initializeSource('mysql',
      ['sh', '-ec', 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root --batch'],
      [
        `CREATE DATABASE \`${name}\`;`,
        `CREATE TABLE \`${name}\`.sample_item (id INT PRIMARY KEY, name VARCHAR(80) NOT NULL);`,
        `INSERT INTO \`${name}\`.sample_item(id,name) VALUES (1,'synthetic');`,
        `CREATE USER '${user}'@'%' IDENTIFIED BY '${password}';`,
        `GRANT SELECT, SHOW VIEW ON \`${name}\`.* TO '${user}'@'%';`,
      ].join('\n'));
  } else {
    // PostgreSQL 使用独立 Schema，并撤去合成库对 PUBLIC 的建表和连接资格。
    const container = process.env.DATAOCEAN_B_POSTGRES_CONTAINER;
    assert.match(container ?? '', /^[a-zA-Z0-9][a-zA-Z0-9_.-]+$/, '请指定已核验的 PostgreSQL 验收容器');
    const psql = ['psql', '-X', '-v', 'ON_ERROR_STOP=1', '-U', 'postgres'];
    initializeSource(container, [...psql, '-d', 'postgres'], [
      `CREATE DATABASE ${name};`,
      `CREATE ROLE ${user} LOGIN PASSWORD '${password}';`,
      `REVOKE CONNECT, CREATE, TEMPORARY ON DATABASE ${name} FROM PUBLIC;`,
      `GRANT CONNECT ON DATABASE ${name} TO ${user};`,
    ].join('\n'));
    initializeSource(container, [...psql, '-d', name], [
      'CREATE SCHEMA sales;',
      'CREATE TABLE sales.sample_item (id INTEGER PRIMARY KEY, name VARCHAR(80) NOT NULL);',
      "INSERT INTO sales.sample_item(id,name) VALUES (1,'synthetic');",
      `GRANT USAGE ON SCHEMA sales TO ${user};`,
      `GRANT SELECT ON TABLE sales.sample_item TO ${user};`,
    ].join('\n'));
  }
  return { name, user, password };
}

/**
 * 普通防重提交，明确复用公共会话的安全边界。
 */
function write(client, path, body, method = 'POST', command = crypto.randomUUID()) {
  return client.ok(path, { method, body, command });
}

/**
 * 当前共享配置修改使用后台返回的真实核对凭据。
 */
async function configure(client, path, body) {
  const preview = await client.ok(`${path}/impact-preview`, { method: 'POST', body });
  return write(client, path, { ...body, reviewToken: preview.reviewToken }, 'PUT');
}

/**
 * 审批、核定和撤回都使用真实后端核对。
 */
async function action(client, row, payload) {
  const path = `/access/requests/${row.id}`;
  const body = { expectedVersion: row.version, ...payload };
  const preview = await client.ok(`${path}/action-preview`, { method: 'POST', body });
  return write(client, `${path}/actions`, { ...body, reviewToken: preview.reviewToken });
}

/**
 * 使用真实连接测试及核对创建一个启用的数据源。
 */
async function addSource(admin, template, database, name) {
  const configuration = {
    ...template.configuration,
    name,
    databaseName: database.name,
    account: database.user,
    schemas: template.configuration.databaseType === 'POSTGRESQL' ? ['sales'] : [],
    technicalContactId: null,
    businessContactId: null,
  };
  const runtimePolicy = template.runtimePolicy;
  const verified = await admin.ok('/datasources/connection-checks', {
    method: 'POST',
    command: crypto.randomUUID(),
    body: { configuration, runtimePolicy, password: database.password },
  }, 201);
  assert.equal(verified.canEnable, true, '合成只读源的真实连接检查必须通过');
  const proposal = {
    configuration, runtimePolicy, credentialProvided: true,
    checkId: verified.checkId, targetLifecycle: 'ENABLED',
  };
  const review = await admin.ok('/datasources/impact-preview', { method: 'POST', body: { proposal } });
  const saved = await admin.ok('/datasources', {
    method: 'POST',
    command: crypto.randomUUID(),
    body: { proposal, password: database.password, reviewToken: review.reviewToken },
  }, 201);
  return { id: saved.targetId, version: verified.detectedVersion };
}

/**
 * 以实际版本和已保存的凭据测试处理数据源生命周期。
 */
async function lifecycle(admin, sourceId, actionCode) {
  const path = `/datasources/${sourceId}`;
  const row = await admin.ok(path);
  const proposal = { reason: '合成验收源生命周期复验' };
  if (actionCode === 'RESTORE_SOURCE') {
    // 恢复使用保存的数据库账号开展同一版本的只读测试。
    const check = await admin.ok(`${path}/connection-checks`, {
      method: 'POST',
      body: { configuration: row.configuration, runtimePolicy: row.runtimePolicy, expectedVersion: row.source.version },
    }, 201);
    assert.equal(check.canEnable, true);
    proposal.checkId = check.checkId;
  }
  const body = { action: actionCode, expectedVersion: row.source.version, proposal };
  const preview = await admin.ok(`${path}/impact-preview`, { method: 'POST', body });
  await write(admin, `${path}/lifecycle`, { ...body, reviewToken: preview.reviewToken });
  return admin.ok(path);
}

/**
 * 从正式采集入口建立真实目录，检查终态和快照一致。
 */
async function collect(admin, sourceId) {
  const path = `/datasources/${sourceId}`;
  const row = await admin.ok(path);
  const body = { action: 'START_COLLECTION', expectedVersion: row.source.version, proposal: {} };
  const preview = await admin.ok(`${path}/impact-preview`, { method: 'POST', body });
  const accepted = await admin.ok(`${path}/collections`, {
    method: 'POST',
    command: crypto.randomUUID(),
    body: { expectedVersion: body.expectedVersion, reviewToken: preview.reviewToken },
  }, 202);
  for (let attempt = 0; attempt < 40; attempt += 1) {
    // 轮询原任务，不为等待中的任务重复提交。
    const task = await admin.ok(`/collection-tasks/${accepted.taskId}`);
    if (!['QUEUED', 'RUNNING'].includes(task.state)) {
      assert.equal(task.state, 'SUCCEEDED');
      const directory = await admin.ok(`${path}/catalog`);
      assert.equal(directory.currentSnapshotId, task.content.snapshotId);
      assert.equal(directory.readableObjectCount, 1);
      return task.content;
    }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  throw new Error('本机合成源的真实采集未在验证预算内结束');
}

const fixture = await new IdentityFixture().start(process.env.DATAOCEAN_B_ADMIN_PASSWORD);
assert.match(fixture.admin.base, /^http:\/\/127\.0\.0\.1:\d+$/);
const { admin } = fixture;
const checked = [];
const target = process.env.DATAOCEAN_B_SOURCE_ID;
assert.match(target ?? '', /^\d+$/, '请指定已核验的本机合成测试源 ID');
const template = await admin.ok(`/datasources/${target}`);
const databaseTypes = {
  'mysql-loopback': 'MYSQL',
  'postgres-loopback': 'POSTGRESQL',
};
const databaseType = databaseTypes[process.env.DATAOCEAN_B_FIXTURE];
assert.ok(databaseType, '请明确验收使用的本机源库类型');
assert.equal(template.configuration.databaseType, databaseType);
assert.equal(template.configuration.host, '127.0.0.1');
const database = prepareSource(fixture.prefix, databaseType);
const [primarySource, secondarySource] = [
  await addSource(admin, template, database, `${fixture.prefix} 商品验收源`),
  await addSource(admin, template, database, `${fixture.prefix} 分析验收源`),
];
const source = primarySource.id;
const second = secondarySource.id;
checked.push(`真实 ${databaseType} 专用只读账号、分项测试、核对启用`);
assert.equal((await collect(admin, source)).analysis, 'INITIAL_BASELINE');
assert.equal((await collect(admin, source)).analysis, 'NO_CHANGE');
// 按原样向两个列表传入中文，ASCII 任务号和变化编码均不得导致存储错误。
const keyword = encodeURIComponent('库存');
assert.equal((await admin.ok(`/datasources/${source}/collections?taskNoKeyword=${keyword}`)).total, 0);
assert.equal((await admin.ok(`/datasources/${source}/changes?keyword=${keyword}`)).total, 0);
checked.push('真实源库首次采集生成基线，重复采集无变化，任务与目录快照一致');

// 错误密码只阻断当前测试，既有运行凭据和成功目录保持可用。
const savedSource = await admin.ok(`/datasources/${source}`);
const rejectedCheck = await admin.ok(`/datasources/${source}/connection-checks`, {
  method: 'POST',
  command: crypto.randomUUID(),
  body: {
    configuration: savedSource.configuration,
    runtimePolicy: savedSource.runtimePolicy,
    expectedVersion: savedSource.source.version,
    password: `Invalid${crypto.randomUUID()}!`,
  },
}, 201);
assert.equal(rejectedCheck.canEnable, false);
assert.equal(rejectedCheck.items.find(({ code }) => code === 'AUTHENTICATION').status, 'FAIL');
assert.equal(rejectedCheck.items.find(({ code }) => code === 'ENUMERATION').status, 'UNVERIFIED');
const unresolvedCheck = await admin.ok('/datasources/connection-checks', {
  method: 'POST',
  command: crypto.randomUUID(),
  body: {
    configuration: { ...savedSource.configuration, host: 'dataocean-acceptance.invalid' },
    runtimePolicy: savedSource.runtimePolicy,
    password: database.password,
  },
}, 201);
assert.equal(unresolvedCheck.canEnable, false);
assert.match(unresolvedCheck.items.find(({ code }) => code === 'NETWORK').message, /无法解析/);
assert.equal(unresolvedCheck.items.find(({ code }) => code === 'AUTHENTICATION').status, 'UNVERIFIED');
assert.equal((await admin.ok(`/datasources/${source}`)).currentSnapshotId, savedSource.currentSnapshotId);
assert.equal((await collect(admin, source)).analysis, 'NO_CHANGE');
checked.push('认证与 DNS 故障分别提示，后续未执行，当前目录和凭据可继续使用');

const reviewerCodes = ['access-requests.view', 'access-requests.review', 'access-requests.reject', 'access-requests.supplement'];
const selfCodes = ['my-requests.view', 'my-requests.apply', 'my-requests.withdraw', 'my-access.view'];
const [employeeRole, reviewRole, dept, otherDept] = [
  await fixture.role('申请人', selfCodes),
  await fixture.role('审批人', reviewerCodes),
  await fixture.department('access'),
  await fixture.department('other'),
];
const auditReviewRole = await fixture.role('审批审计人', ['audit.view', 'grants.view']);
const auditOnlyRole = await fixture.role('仅审计', ['audit.view']);
const applicant = await fixture.user('applicant', dept, [employeeRole, reviewRole]);
const approver = await fixture.user('approver', otherDept, [reviewRole, auditReviewRole]);
const outsider = await fixture.user('outsider', otherDept, [reviewRole]);
const auditor = await fixture.user('auditor', otherDept, [auditOnlyRole]);
const user = await fixture.activate(applicant);
const reviewer = await fixture.activate(approver);
const unrelated = await fixture.activate(outsider);
const auditOnly = await fixture.activate(auditor);
// 先只为第一个来源指定替代审批人，再观察第二个来源补齐责任前后的同一份审计。
const responsibility = { expectedVersion: 0, primaryUserId: applicant.id, alternateUserId: approver.id };
await configure(admin, `/access/responsibilities/${source}`, responsibility);
// 部分配置时应能区分已分派和待配置来源，回读必须使用同一个人员编号。
const responsibilityRows = (await admin.ok('/access/responsibilities?keyword=' + fixture.prefix)).items;
const assigned = responsibilityRows.find(row => row.source.id === source);
assert.equal(assigned.primary.id, applicant.id);
assert.equal(assigned.alternate.id, approver.id);
assert.equal(responsibilityRows.find(row => row.source.id === second).state, 'UNCONFIGURED');
const approvers = await admin.ok('/access/approver-options?keyword=' + fixture.prefix);
assert.ok(approvers.items.some(row => row.id === approver.id));
assert.ok(!approvers.items.some(row => row.id === auditor.id));
const selectable = await admin.ok('/access/source-options?keyword=' + fixture.prefix);
assert.deepEqual(new Set(selectable.items.map(row => row.id)), new Set([source, second]));
checked.push('来源选项、负责人筛选、当前可审批资格和待分流状态');
const receive = (id) => user.ok(`/access/requests/${id}`);
const submit = (suffix, sourceIds, draft = false) => write(user, '/access/my-requests', {
  purpose: `${fixture.prefix} ${suffix}`, dataNeeded: '汇总合成商品数据', sourceIds, draft,
});
const mixed = await submit('多来源分派审计', [source, second]);
const submitted = await receive(mixed.targetId);
assert.deepEqual(submitted.items.map(item => item.state).sort(), ['PENDING', 'ROUTING']);
await configure(admin, `/access/responsibilities/${second}`, responsibility);
const reassigned = await receive(mixed.targetId);
assert.deepEqual(reassigned.items.map(item => item.state), ['PENDING', 'PENDING']);
const submissionAudit = await fixture.auditFor(mixed.targetId, mixed.commandId);
for (const item of submitted.items) {
  // 当前责任改变后，各子项仍须回看提交时的分派。
  const change = submissionAudit.changes.find(entry => entry.field === `items[${item.id}].state`);
  assert.equal(change.after, item.state);
  assert.ok(change.label.includes(item.source.name));
}
await action(user, reassigned, { action: 'WITHDRAW' });
// 新规则只对拟保存正文判定问数支持情况，核对尚无任何授权引用。
const proposedRule = {
  name: `${fixture.prefix} 成本限制`, content: '不得返回合成商品成本',
};
const newRulePreview = await admin.ok('/access/rules/impact-preview', { method: 'POST', body: proposedRule });
assert.equal(newRulePreview.queryExecutable, false);
assert.deepEqual(newRulePreview.sources, []);
const rule = await write(admin, '/access/rules', { ...proposedRule, reviewToken: newRulePreview.reviewToken });
const extra = await write(admin, '/access/rules', {
  name: `${fixture.prefix} 电话限制`, content: '不得返回合成员工电话',
});
// 规则列表条件须取交集，不能仅按名称命中同一批次的另一条规则。
const filters = new URLSearchParams({ keyword: fixture.prefix, ruleName: '电话', ruleContent: '员工电话' });
const filtered = await admin.ok('/access/rules?' + filters);
assert.deepEqual(filtered.items.map(item => item.id), [extra.targetId]);
filters.set('ruleContent', '不存在的测试条件');
assert.equal((await admin.ok('/access/rules?' + filters)).total, 0);
const current = () => user.ok('/access/my-sources');
const created = await submit('独立审批', [source]);
let row = await receive(created.targetId);
assert.equal(row.items[0].assignee.id, approver.id);
const denied = { expectedVersion: row.version, action: 'APPROVE', itemId: row.items[0].id, ruleIds: [rule.targetId] };
for (const client of [user, unrelated]) {
  // 越权审批和自批均由真实接口拒绝。
  const result = await client.request(`/access/requests/${row.id}/action-preview`, { method: 'POST', body: denied });
  assert.equal(result.status, 403);
}
assert.equal((await unrelated.ok('/access/requests?queue=PENDING')).total, 0);
assert.equal((await reviewer.ok(`/access/requests?queue=PENDING&requestId=${row.id}`)).total, 1);
assert.equal((await current()).length, 0);
await action(reviewer, row, { action: 'APPROVE', itemId: row.items[0].id, ruleIds: [rule.targetId] });
row = await receive(row.id);
assert.equal(row.items[0].state, 'EFFECTIVE');
assert.equal(row.items[0].handler.id, approver.id);
assert.equal((await current())[0].rules[0].content, '不得返回合成商品成本');
checked.push('替代分派、自批拒绝、非负责人拒绝、独立批准立即生效');
assert.equal((await lifecycle(admin, source, 'DISABLE_SOURCE')).source.lifecycle, 'DISABLED');
assert.equal((await current()).length, 0);
assert.equal((await lifecycle(admin, source, 'RESTORE_SOURCE')).source.lifecycle, 'ENABLED');
assert.equal((await current()).length, 1);
checked.push('停用即失去当前访问，真实检查后恢复有效来源');

const org = await admin.ok(`/access/departments/${dept.id}`);
await configure(admin, `/access/departments/${dept.id}`, {
  expectedVersion: org.version, sources: [{ sourceId: source, ruleIds: [rule.targetId, extra.targetId] }],
});
assert.equal((await current())[0].rules.length, 2);
assert.equal((await current())[0].origins.length, 2);
assert.equal((await admin.ok(`/access/department-grants?sourceId=${source}`)).total, 1);
assert.equal((await user.ok('/access/my-grants')).total, 1);
assert.equal((await user.ok('/access/my-department-grants')).items[0].state, 'EFFECTIVE');
// 同一源的两种有效引用应各计一次，支持情况读取拟保存的新正文。
const supportedPreview = await admin.ok(`/access/rules/${rule.targetId}/impact-preview`, {
  method: 'POST', body: { expectedVersion: rule.version, name: proposedRule.name, content: '不得返回商品采购成本或采购单价。' },
});
assert.equal(supportedPreview.queryExecutable, true);
assert.deepEqual(supportedPreview.sources.map(({ source, personalGrants, departmentConfigurations }) =>
  [source.id, personalGrants, departmentConfigurations]), [[source, 1, 1]]);
const updatedRule = await configure(admin, `/access/rules/${rule.targetId}`, {
  expectedVersion: rule.version, name: `${fixture.prefix} 成本限制`, content: '不得返回合成商品成本、采购单价',
});
/**
 * 只核对当前仍在生效的引用，预览本身不写入授权或规则修订。
 */
const currentRuleSources = async () => (await admin.ok(`/access/rules/${rule.targetId}/impact-preview`, {
  method: 'POST', body: { expectedVersion: updatedRule.version, ...proposedRule },
})).sources;
assert.equal((await current())[0].rules[0].content, '不得返回合成商品成本、采购单价');
assert.equal((await receive(row.id)).items[0].rules[0].content, '不得返回合成商品成本');
const grant = (await admin.ok(`/access/grants?requestId=${row.id}`)).items[0];
const revoke = { expectedVersion: grant.version, reason: '撤销验收个人来源，保留直属部门来源' };
const preview = await admin.ok(`/access/grants/${grant.id}/revoke-preview`, { method: 'POST', body: revoke });
assert.match(preview.warnings.join(''), /保留/);
await write(admin, `/access/grants/${grant.id}/revoke`, { ...revoke, reviewToken: preview.reviewToken });
assert.equal((await current())[0].origins.length, 1);
assert.equal((await current())[0].origins[0].kind, 'DEPARTMENT');
const departmentOnly = await currentRuleSources();
assert.deepEqual(departmentOnly.map(ref => [ref.source.id, ref.personalGrants, ref.departmentConfigurations]), [[source, 0, 1]]);
assert.equal((await admin.ok(`/access/grants?requestId=${row.id}`)).items[0].state, 'ENDED');
const configured = await admin.ok(`/access/departments/${dept.id}`);
await configure(admin, `/access/departments/${dept.id}`, { expectedVersion: configured.version, sources: [] });
assert.equal((await current()).length, 0);
assert.equal((await user.ok('/access/my-department-grants')).items[0].state, 'ENDED');
const endedRuleSources = await currentRuleSources();
assert.deepEqual(endedRuleSources, []);
checked.push('部门与个人双来源、规则正文实时合并、历史修订保留、撤销后实际失权');

const unknown = await submit('未知源补充', []);
row = await receive(unknown.targetId);
assert.equal(row.items[0].state, 'ROUTING');
assert.equal((await fixture.auditFor(unknown.targetId, unknown.commandId)).changes[0].after, 'ROUTING');
assert.equal((await admin.ok(`/access/requests?queue=ROUTING&requestId=${row.id}`)).total, 1);
// 正式核对先告诉操作者真实接手人和调整范围。
const routingPreview = await admin.ok(`/access/requests/${row.id}/action-preview`, {
  method: 'POST', body: { expectedVersion: row.version, action: 'ROUTE', itemId: row.items[0].id, sourceId: source },
});
assert.match(routingPreview.changes.find(({ field }) => field === 'assignee').after, new RegExp(approver.username));
await action(admin, row, { action: 'ROUTE', itemId: row.items[0].id, sourceId: source });
row = await receive(row.id);
await action(reviewer, row, { action: 'SUPPLEMENT', itemId: row.items[0].id, reason: '说明汇总口径' });
row = await receive(row.id);
assert.equal(row.items[0].state, 'NEEDS_SUPPLEMENT');
const supplementPreview = await user.ok(`/access/my-requests/submission-preview?id=${row.id}`, {
  method: 'POST',
  body: { expectedVersion: row.version, purpose: row.purpose, dataNeeded: row.dataNeeded, supplement: '按月汇总', draft: false },
});
assert.equal(supplementPreview.changes.find(({ field }) => field === 'state').after, '待审批');
assert.ok(supplementPreview.changes.some(({ field, after }) => field === 'source' && after.includes('商品验收源')));
await write(user, `/access/my-requests/${row.id}`, {
  expectedVersion: row.version, purpose: row.purpose, dataNeeded: row.dataNeeded, supplement: '按月汇总', draft: false,
}, 'PUT');
row = await receive(row.id);
const handled = await reviewer.ok(`/access/requests/${row.id}/handled`);
assert.equal(handled.items[0].state, 'NEEDS_SUPPLEMENT');
assert.equal(handled.items[0].reason, '说明汇总口径');
assert.equal(handled.items[0].application.purpose, row.purpose);
assert.equal((await reviewer.ok(`/access/requests?queue=HANDLED&state=NEEDS_SUPPLEMENT&sourceId=${source}&requestId=${row.id}`)).total, 1);
assert.equal((await unrelated.request(`/access/requests/${row.id}/handled`)).status, 404);
await action(user, row, { action: 'WITHDRAW', itemId: row.items[0].id });
assert.equal((await receive(row.id)).items[0].state, 'WITHDRAWN');
const activities = await user.ok(`/access/my-requests/${row.id}/history`);
assert.deepEqual(activities.map(({ action }) => action), ['WITHDRAW', 'RESUBMIT', 'SUPPLEMENT', 'ROUTE', 'SUBMIT']);
assert.equal((await unrelated.request(`/access/my-requests/${row.id}/history`)).status, 403);
checked.push('未知源分流、按实际责任核定、补充重提、本人撤回');

// 首次提交草稿时间线和部分补充以真实单据记录为准。
const draft = await submit('草稿首次提交复验', [source], true);
const draftRow = await receive(draft.targetId);
assert.equal(draftRow.items[0].state, 'DRAFT');
assert.equal((await fixture.auditFor(draft.targetId, draft.commandId)).changes[0].after, 'DRAFT');
const firstSubmission = await write(user, `/access/my-requests/${draftRow.id}`, {
  expectedVersion: draftRow.version, purpose: draftRow.purpose, dataNeeded: draftRow.dataNeeded,
  draft: false, sourceIds: [],
}, 'PUT');
assert.equal((await fixture.auditFor(draftRow.id, firstSubmission.commandId)).changes[0].after, 'ROUTING');
assert.deepEqual((await user.ok(`/access/my-requests/${draftRow.id}/history`)).map(({ action }) => action), ['SUBMIT', 'DRAFT']);

const multi = await submit('独立子项部分补充复验', [source, second]);
const beforePartial = await receive(multi.targetId);
const needs = beforePartial.items.find((item) => item.source.id === second);
await action(reviewer, beforePartial, { action: 'SUPPLEMENT', itemId: needs.id, reason: '补充独立子项的时间范围' });
const supplement = await receive(multi.targetId);
await write(user, `/access/my-requests/${supplement.id}`, {
  expectedVersion: supplement.version, purpose: '分析源按周限定范围', dataNeeded: '只要最近两周数据',
  supplement: '按自然周统计', draft: false,
}, 'PUT');
const afterPartial = await receive(multi.targetId);
assert.equal(afterPartial.purpose, beforePartial.purpose);
assert.equal(afterPartial.items.find((item) => item.source.id === source).application, null);
assert.equal(afterPartial.items.find((item) => item.source.id === second).application.dataNeeded, '只要最近两周数据');
assert.equal((await reviewer.ok(`/access/requests?queue=PENDING&sourceId=${second}&requestId=${multi.targetId}`)).items[0].items.length, 1);
checked.push('草稿首次提交、部分补充隔离、原处理人历史和子项查询一致');

const joint = await submit('联合审批', []);
row = await receive(joint.targetId);
await action(reviewer, row, { action: 'PLAN', sourceIds: [source, second], joint: true, reason: '需合并核查' }).catch(async (error) => {
  // 业务分流权不由审批角色继承，低权限账号直接提交被拒绝。
  assert.match(error.message, /403/);
  await action(admin, row, { action: 'PLAN', sourceIds: [source, second], joint: true, reason: '需合并核查' });
});
row = await receive(row.id);
const first = row.items[0];
await action(reviewer, row, { action: 'APPROVE', itemId: first.id, ruleIds: [rule.targetId] });
assert.equal((await current()).length, 0);
const incompleteJoint = await currentRuleSources();
assert.deepEqual(incompleteJoint, []);
row = await receive(row.id);
assert.equal(row.items[0].state, 'APPROVED');
const last = { expectedVersion: row.version, action: 'APPROVE', itemId: row.items[1].id, ruleIds: [extra.targetId] };
const route = `/access/requests/${row.id}`;
const reviewed = await reviewer.ok(`${route}/action-preview`, { method: 'POST', body: last });
const race = await Promise.all([1, 2].map(() => reviewer.request(`${route}/actions`, {
  method: 'POST', command: crypto.randomUUID(), body: { ...last, reviewToken: reviewed.reviewToken },
})));
assert.equal(race.filter((reply) => reply.status === 200).length, 1);
assert.equal(race.filter((reply) => reply.status === 409).length, 1);
assert.equal((await current()).length, 2);
assert.equal((await lifecycle(admin, second, 'DISABLE_SOURCE')).source.lifecycle, 'DISABLED');
assert.equal((await current()).length, 0);
const suspendedJoint = await currentRuleSources();
assert.deepEqual(suspendedJoint, []);
assert.equal((await admin.ok(`/access/grants?requestId=${row.id}&state=SUSPENDED`)).total, 2);
assert.equal((await lifecycle(admin, second, 'RESTORE_SOURCE')).source.lifecycle, 'ENABLED');
assert.equal((await current()).length, 2);
const restoredJoint = await currentRuleSources();
assert.equal(restoredJoint.length, 1);
const jointGrants = await admin.ok(`/access/grants?requestId=${row.id}`);
assert.equal(jointGrants.total, 2);
const one = jointGrants.items[0];
const batchRevoke = { expectedVersion: one.version, reason: '核验联合来源整组撤销' };
const batchPreview = await admin.ok(`/access/grants/${one.id}/revoke-preview`, { method: 'POST', body: batchRevoke });
assert.equal(batchPreview.warnings.length, 2);
const commandBody = { ...batchRevoke, reviewToken: batchPreview.reviewToken };
const command = crypto.randomUUID();
await write(admin, `/access/grants/${one.id}/revoke`, commandBody, 'POST', command);
await write(admin, `/access/grants/${one.id}/revoke`, commandBody, 'POST', command);
assert.equal((await current()).length, 0);
assert.equal((await admin.ok(`/access/grants?requestId=${row.id}&state=ENDED`)).total, 2);
checked.push('联合首项等待、末项并发唯一成功、整组暂停及撤销、防重命令重放');

// 从真实审计读回审批时点的生效状态，并核对撤销来源可精确回查。
const approvals = await reviewer.ok(
  `/iam/audit-records?actionCode=access-requests.review&outcome=SUCCESS&target=${joint.targetId}`,
);
assert.equal(approvals.total, 2);
assert.deepEqual(approvals.items.map(({ approvalEffect }) => approvalEffect), ['EFFECTIVE', 'APPROVED']);
assert.ok(approvals.items.every((record) => record.actor.userId === approver.id));
const effectiveAudit = await reviewer.ok(`/iam/audit-records/${approvals.items[0].id}`);
assert.equal(effectiveAudit.approvalEffect, 'EFFECTIVE');
assert.ok(effectiveAudit.securityVersion);
const byGrant = await reviewer.ok(`/access/grant-directory?grantId=${one.id}`);
assert.equal(byGrant.total, 1);
assert.equal(byGrant.items[0].request.id, one.id);
assert.equal(byGrant.items[0].request.state, 'ENDED');
assert.equal((await reviewer.ok(`/access/grant-directory?requestId=${joint.targetId}`)).total, 2);
const revocation = await fixture.auditFor(one.id, command);
assert.equal(revocation.actionCode, 'grants.revoke');
assert.equal((await auditOnly.request(`/iam/audit-records/${effectiveAudit.id}`)).status, 200);
assert.equal((await auditOnly.request(`/access/requests/${joint.targetId}/handled`)).status, 403);
assert.equal((await auditOnly.request(`/access/grant-directory?grantId=${one.id}`)).status, 403);
checked.push('批准与联合生效审计、撤销来源精确回查、独立查看权');

if (process.argv.includes('--rule-preview')) {
  // 规则专项至此已核实全部授权场景，完整 B 批入口继续处理附件及退役。
  const directory = process.env.DATAOCEAN_B_REPORT_DIR ?? 'output/acceptance/data-access';
  await mkdir(directory, { recursive: true });
  await writeFile(`${directory}/rule-preview.json`, JSON.stringify({
    databaseType, syntheticSchema: database.name, newRuleExecutable: newRulePreview.queryExecutable,
    editedRuleExecutable: supportedPreview.queryExecutable, bothOrigins: supportedPreview.sources,
    departmentOnly, endedRuleSources, incompleteJoint, suspendedJoint, restoredJoint,
  }, null, 2) + '\n');
  console.log('输出限制专项通过：新增、编辑、双重引用、撤销与联合来源暂停及恢复。');
  process.exit(0);
}

// 从真实上传入口保存资料和附件，后续只读回当时的具体修订。
const attachmentText = '合成说明原件\n';
const noteBody = new FormData();
noteBody.set('metadata', new Blob([JSON.stringify({
  sourceId: second, title: `${fixture.prefix} 商品业务说明`, body: '第一版合成业务说明',
})], { type: 'application/json' }));
noteBody.append('files', new Blob([attachmentText], { type: 'text/plain' }), 'fixture.txt');
const note = await write(admin, '/business-notes', noteBody);
const notePath = `/business-notes/${note.targetId}`;
const original = await admin.ok(notePath);
assert.equal(original.content.revision, 1);
assert.equal(original.content.attachments.length, 1);
assert.equal((await admin.ok(`/business-notes?sourceId=${second}&keyword=${fixture.prefix}`)).total, 1);
const noteEdit = new FormData();
noteEdit.set('metadata', new Blob([JSON.stringify({
  expectedVersion: original.note.version, title: original.note.title, body: '第二版合成业务说明',
  keptAttachmentIds: [],
})], { type: 'application/json' }));
await write(admin, `${notePath}/revisions`, noteEdit);
const currentNote = await admin.ok(notePath);
assert.equal(currentNote.content.revision, 2);
assert.equal(currentNote.content.attachments.length, 0);
const historicNote = await admin.ok(`${notePath}?revision=1`);
assert.equal(historicNote.content.body, '第一版合成业务说明');
const download = `${notePath}/revisions/1/files/${historicNote.content.attachments[0].id}`;
const deniedDownload = await unrelated.request(download);
assert.equal(deniedDownload.status, 403);
const originalFile = await fetch(`${admin.base}/api/v1${download}`, {
  headers: { Cookie: [...admin.cookies].map(([name, value]) => `${name}=${value}`).join('; ') },
});
assert.equal(originalFile.status, 200);
assert.match(originalFile.headers.get('content-disposition'), /^attachment/);
assert.equal(await originalFile.text(), attachmentText);
assert.equal((await admin.request(download.replace('/revisions/1/', '/revisions/2/'))).status, 404);
const withdrawal = { action: 'WITHDRAW', expectedVersion: currentNote.note.version, reason: '合成资料撤下验收' };
const withdrawalPreview = await admin.ok(`${notePath}/state-preview`, { method: 'POST', body: withdrawal });
await write(admin, `${notePath}/state`, { ...withdrawal, reviewToken: withdrawalPreview.reviewToken });
const withdrawnNote = await admin.ok(notePath);
assert.equal(withdrawnNote.note.state, 'WITHDRAWN');
assert.equal(withdrawnNote.content.revision, 2);
const restoration = { action: 'RESTORE', expectedVersion: withdrawnNote.note.version };
const restorationPreview = await admin.ok(`${notePath}/state-preview`, { method: 'POST', body: restoration });
await write(admin, `${notePath}/state`, { ...restoration, reviewToken: restorationPreview.reviewToken });
assert.equal((await admin.ok(notePath)).note.state, 'ACTIVE');
checked.push('企业业务说明上传、历史附件下载、跨修订与无权拒绝、撤下与恢复');

// 用专门创建的合成账号验证停用会在身份事务内结束已生效的个人来源。
const beforeDisable = await submit('账号停用复验', [second]);
const forDisable = await receive(beforeDisable.targetId);
await action(reviewer, forDisable, {
  action: 'APPROVE', itemId: forDisable.items[0].id, ruleIds: [extra.targetId],
});
assert.equal((await current()).length, 1);
const account = await admin.ok(`/iam/users/${applicant.id}`);
const disableReason = { reason: '结束本轮合成账号授权' };
await admin.reviewed('/iam/users', 'DISABLE', disableReason, {
  id: applicant.id, version: account.version, path: '/disable', method: 'POST',
});
assert.equal((await admin.ok(`/access/users/${applicant.id}/sources`)).length, 0);
assert.equal((await admin.ok(`/access/grants?requestId=${forDisable.id}&state=ENDED`)).total, 1);
assert.equal((await user.request('/access/my-sources')).status, 401);
checked.push('账号停用同事务结束个人授权并阻断原登录态');

assert.equal((await lifecycle(admin, source, 'DISABLE_SOURCE')).source.lifecycle, 'DISABLED');
assert.equal((await lifecycle(admin, source, 'RESTORE_SOURCE')).source.lifecycle, 'ENABLED');
assert.equal((await lifecycle(admin, source, 'DISABLE_SOURCE')).source.lifecycle, 'DISABLED');
const retired = await lifecycle(admin, source, 'RETIRE_SOURCE');
assert.equal(retired.source.lifecycle, 'RETIRED');
assert.equal(retired.credentialConfigured, false);
checked.push('真实只读测试、停用、恢复、退役及凭据解除');

const directory = process.env.DATAOCEAN_B_REPORT_DIR ?? 'output/acceptance/data-access';
await mkdir(directory, { recursive: true });
await writeFile(`${directory}/api-report.json`, JSON.stringify({
  passed: checked,
  runtime: fixture.admin.base,
  databaseType,
  sourceVersion: primarySource.version,
  syntheticSchema: database.name,
  sources: [source, second],
  requestId: joint.targetId,
  audit: { approvalId: effectiveAudit.id, revokeId: revocation.id, grantId: one.id },
  browserActors: { approver: approver.username, auditOnly: auditor.username },
  noteId: note.targetId,
}, null, 2) + '\n');
console.log(checked.join('\n'));
