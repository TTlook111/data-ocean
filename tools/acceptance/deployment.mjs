import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { checkQueryModels } from './query-models.mjs';
import { checkQueryStorage } from './query-storage.mjs';

// 复用已有验收入口，所有写入只面向调用者明确指定的本机隔离 Java 服务。
const repo = fileURLToPath(new URL('../../', import.meta.url));
const { values } = parseArgs({
  options: {
    'java-url': { type: 'string' },
    'python-url': { type: 'string' },
    'web-url': { type: 'string' },
    'report-dir': { type: 'string' },
    'data-access': { type: 'string', default: 'none' },
    // 可脱离业务样例单独核对部署机至提供方的实际模型连接。
    'query-models': { type: 'boolean' },
    // 仅使用本机 Milvus 管理端口，不向业务 SDK 端口发送 HTTP 探测。
    'milvus-url': { type: 'string' },
    'retail-source': { type: 'string' },
    'retail-user': { type: 'string' },
    'retail-oracle': { type: 'string' },
    'redis-checkpoint': { type: 'string' },
  },
});
assert.ok(values['report-dir'], '请指定本次独立验收证据目录 --report-dir');
assert.ok(
  ['none', 'rules', 'full'].includes(values['data-access']),
  'data-access 使用 none、rules 或 full',
);
const out = path.resolve(values['report-dir']);
await mkdir(out, { recursive: true });

/**
 * 普通部署验收只向本机明确的服务地址发送 HTTP 请求。
 */
function origin(value, name) {
  assert.ok(value, `请指定 --${name}`);
  const target = new URL(value);
  assert.equal(target.protocol, 'http:', name);
  assert.ok(['127.0.0.1', 'localhost'].includes(target.hostname), `${name} 须为本机隔离服务`);
  assert.ok(
    !target.username &&
      !target.password &&
      target.pathname === '/' &&
      !target.search &&
      !target.hash,
    name,
  );
  return target.origin;
}
const java = origin(values['java-url'], 'java-url');
const python = origin(values['python-url'], 'python-url');
const web = origin(values['web-url'], 'web-url');
const retail = [values['retail-source'], values['retail-user'], values['retail-oracle']];
const milvus = values['milvus-url'] !== undefined || retail.some(Boolean)
  ? origin(values['milvus-url'] ?? 'http://127.0.0.1:9091', 'milvus-url')
  : null;
const report = { checkedAt: new Date().toISOString(), endpoints: { java, python, web }, steps: [] };

/**
 * 每项结论单独写入，受环境限制或未选中的项目保持明确状态。
 */
async function record(name, status, details = {}) {
  report.steps.push({ name, status, ...details });
  await writeFile(path.join(out, 'deployment.json'), JSON.stringify(report, null, 2) + '\n');
  console.log(status, name, details.reason ?? '');
}

/**
 * 独立用例失败后继续完成其他仍可运行的验收。
 */
async function check(name, action) {
  const started = Date.now();
  let facts;
  try {
    facts = await action();
  } catch (error) {
    // 只记录此处固定断言或原脚本退出状态，不输出接口正文。
    await record(name, 'failed', { reason: error.message, elapsedMs: Date.now() - started });
    return false;
  }
  await record(name, 'passed', { elapsedMs: Date.now() - started, ...facts });
  return true;
}

/**
 * 每次启动独立进程调用现有脚本，不将真实连接参数写进报告。
 */
function existing(program, args, { cwd = repo, env = {} } = {}) {
  const result = spawnSync(program, args, {
    cwd,
    stdio: 'inherit',
    env: { ...process.env, ...env },
  });
  assert.ok(!result.error, `无法启动 ${program}`);
  assert.equal(result.status, 0, `原验收命令未通过，退出码 ${result.status}`);
}

/**
 * 健康仅表示正式服务能应答，业务能力由后续用例确认。
 */
async function health(endpoint) {
  const response = await fetch(endpoint, { signal: AbortSignal.timeout(10000), redirect: 'error' });
  assert.equal(response.status, 200, '健康请求未成功');
  const result = await response.json().catch(() => null);
  assert.ok(result?.code === 200, '健康响应业务码异常');
  assert.ok(result.data?.status === 'UP', '服务健康状态异常');
  return result.data;
}

const javaReady = await check('Java 平台及会话存储健康', async () => {
  await health(java + '/api/v1/health');
});
const pythonReady = await check('正式 Python API 存活', async () => {
  const data = await health(python + '/health');
  assert.ok(data.service === 'dataocean-ai', 'Python 健康响应服务标识异常');
  return { version: data.version };
});
await check('React 生产页面、模块及 API 代理', async () => {
  const page = await fetch(web + '/login', {
    signal: AbortSignal.timeout(10000),
    redirect: 'error',
  });
  assert.equal(page.status, 200, '登录页面不可读');
  const html = await page.text();
  assert.ok(html.includes('id="root"'), '前端入口未包含应用挂载点');
  const source = html.match(/<script\b[^>]*\bsrc="(\/assets\/[^"]+\.js)"/iu)?.[1];
  assert.ok(source, '登录页面未引用生产构建入口');
  const script = await fetch(new URL(source, web), {
    signal: AbortSignal.timeout(10000),
    redirect: 'error',
  });
  assert.equal(script.status, 200, '生产模块不可读');
  assert.match(script.headers.get('content-type') ?? '', /javascript/iu);
  await health(web + '/api/v1/health');
});

if (javaReady) {
  // A 批沿用正式身份边界用例。
  await check('IAM 真实 API 回归', () =>
    existing(process.execPath, ['tools/acceptance/iam-api.mjs'], {
      env: { DATAOCEAN_ACCEPTANCE_URL: java, DATAOCEAN_IAM_REPORT_DIR: path.join(out, 'iam') },
    }),
  );
} else {
  await record('IAM 真实 API 回归', 'blocked', { reason: 'Java 健康检查未通过' });
}
if (values['data-access'] === 'none') {
  // B 批部分场景需要已核实的隔离业务源和独立 OSS 前缀。
  await record('B 批授权与接入', 'not_run', { reason: '未选用规则专项或完整 B 批' });
} else if (!javaReady || !process.env.DATAOCEAN_B_SOURCE_ID || !process.env.DATAOCEAN_B_FIXTURE) {
  await record('B 批授权与接入', 'blocked', { reason: '缺少健康 Java 或已核实的 B 批业务源参数' });
} else {
  const args = ['tools/acceptance/data-access.mjs'];
  if (values['data-access'] === 'rules') {
    // 继续沿用 B 批脚本自身的规则预览专项。
    args.push('--rule-preview');
  }
  await check('B 批授权与接入', () => {
    existing(process.execPath, args, {
      env: {
        DATAOCEAN_ACCEPTANCE_URL: java,
        DATAOCEAN_B_REPORT_DIR: path.join(out, 'data-access'),
      },
    });
    return { mode: values['data-access'] };
  });
}

const storageCheck = '问数向量存储及日志状态';
let storageReady = false;
if (milvus) {
  // 单独报告向量服务，即使模型或应用不可用也能定位存储故障。
  report.endpoints.milvus = milvus;
  storageReady = await check(storageCheck, () => checkQueryStorage(milvus));
} else {
  await record(storageCheck, 'not_run', { reason: '未选择向量存储或真实问数验收' });
}
const modelCheck = '问数关键模型连接';
let modelsReady = false;
if (!values['query-models'] && !retail.some(Boolean)) {
  // 存活检查不代表模型可用，未选择问数验收时明确留空。
  await record(modelCheck, 'not_run', { reason: '未选择模型连接或真实问数验收' });
} else if (!javaReady || !pythonReady) {
  // 避免在服务未启动时将故障误报成提供方连接失败。
  await record(modelCheck, 'blocked', { reason: 'Java 或 Python 未就绪' });
} else if (!values['query-models'] && !storageReady) {
  // 存储异常时跳过零售场景附带的模型调用，显式选择的独立连接测试仍可执行。
  await record(modelCheck, 'blocked', { reason: '向量存储检查未通过，跳过零售场景的模型调用' });
} else {
  modelsReady = await check(modelCheck, () => checkQueryModels(java));
}
if (!retail.some(Boolean)) {
  await record('零售真实问数', 'not_run', { reason: '未提供已发布的零售合成来源' });
} else if (!storageReady) {
  // 即使独立模型连接成功，也不能越过向量存储故障继续提交问数。
  await record('零售真实问数', 'blocked', { reason: '向量存储检查未通过' });
} else if (
  !modelsReady ||
  !retail.every(Boolean) ||
  !process.env.DATAOCEAN_RETAIL_ACCEPTANCE_PASSWORD
) {
  await record('零售真实问数', 'blocked', {
    reason: '问数模型连接未通过，或缺少已发布零售来源、独立 SQL 真值或验收口令',
  });
} else {
  // 已发布零售题通过真实检索、模型、只读源和 Java 交付。
  await check('零售真实问数', () =>
    existing(process.execPath, [
      'tools/acceptance/retail-sales.mjs',
      java,
      ...retail,
      path.join(out, 'retail.json'),
    ]),
  );
}

if (!values['redis-checkpoint']) {
  await record('Python 真实检查点测试', 'not_run', { reason: '未指定独立 Redis 检查点' });
} else {
  // 问数现有集成用例各自生成并清理独立命名空间。
  await check('Python 真实检查点测试', () => {
    const redis = new URL(values['redis-checkpoint']);
    assert.ok(
      redis.protocol === 'redis:' && ['127.0.0.1', 'localhost'].includes(redis.hostname),
      '检查点测试须指向本机已核实的专用 Redis',
    );
    existing(
      'uv',
      ['run', '--locked', '--python', '3.13', 'pytest', '-ra', 'tests/unit/test_query_journal.py'],
      {
        cwd: path.join(repo, 'python-service'),
        env: { DO_QUERY_TEST_REDIS_URL: values['redis-checkpoint'] },
      },
    );
  });
}

if (report.steps.some(({ status }) => status === 'failed' || status === 'blocked')) {
  process.exitCode = 1;
}
