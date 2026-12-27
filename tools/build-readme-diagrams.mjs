import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { basename, dirname, join, relative, resolve, sep } from 'node:path';

// 两个 README 使用相同的拓扑和源码依据，只切换图中的文案。
const root = resolve(import.meta.dirname, '..');
const archify = process.env.ARCHIFY_BIN || join(homedir(), '.agents/skills/archify/bin/archify.mjs');
const exporter = join(dirname(archify), 'export-svg.mjs');

// 行号与已审核的实现版本一起维护，避免无关提交使源码链接漂移。
const repository = {
  url: 'git@github.com:TTlook111/data-ocean.git',
  revision: '8fdadbaba5cf8e2874b01cc6a13c4ebfd31b87eb',
  link_mode: 'local-only',
};

// 同一职责只维护一份源码位置，声明节点和连线时共同引用。
const java = 'backend/src/main/java/com/dataocean/module/';
const python = 'python-service/src/dataocean_ai/';
const frontend = 'frontend/src/modules/query/';
const mapper = 'backend/src/main/resources/mapper/query/QueryRequestMapper.xml';

/**
 * 图源只使用仓库相对路径，行号包含首尾两行。
 */
function ref(path, line, endLine) {
  return { path, line, end_line: endLine };
}

/**
 * 复用实际问数执行器的入口，区分派发前的检查与执行后的交付。
 */
function worker(start, end) {
  return ref(java + 'query/service/QueryWorker.java', start, end);
}

const request = ref(frontend + 'QueryWorkbench.tsx', 690, 715);
const access = ref(java + 'query/service/QueryRunAccess.java', 83, 96);
const search = ref(java + 'query/service/QueryEvidenceRetrieval.java', 84, 150);
const resolution = ref(python + 'query/resolution.py', 1234, 1277);
const compile = worker(1053, 1097);
const review = worker(518, 583);
const gate = worker(780, 823);
const jdbc = ref(java + 'query/service/QueryJdbc.java', 137, 178);
const delivery = worker(1331, 1374);

/**
 * 架构图按实际连接方向排列。浏览器只访问 Java，企业业务库只接受 Java 的只读访问。
 */
function architecture(t) {
  // 让两种语言共用同一画布，给较长的英文职责说明留出宽度。
  function component(id, type, icon, label, sublabel, col, row, sources) {
    return { id, type, icon, label, sublabel, pos: [26 + col * 342, 26 + row * 170], size: [240, 78], sources };
  }

  const sessions = ref('backend/src/main/resources/application.yml', 53, 56);
  const records = ref('docs/architecture/存储与会话状态.md', 9, 10);
  const objects = ref(java + 'datasource/service/NoteAttachmentStorage.java', 78, 111);
  const vectors = ref(python + 'query/retrieval.py', 32, 76);
  const queue = ref(python + 'governance/queue.py', 92, 110);
  const checkpoint = ref(python + 'query/journal.py', 150, 165);
  const inference = ref(python + 'adapters/chat.py', 193, 245);
  const embedding = ref(python + 'query/retrieval.py', 83, 100);

  return {
    schema_version: 1,
    diagram_type: 'architecture',
    title: t('DataOcean 系统架构', 'DataOcean system architecture'),
    layout: { mode: 'auto' },
    components: [
      component('web', 'frontend', 'frontend', t('React 前端', 'React frontend'),
        t('问数工作台 · 管理后台', 'Workbench and administration'), 1, 0,
        [request, ref('frontend/src/app/Application.tsx', 237, 252)]),
      component('backend', 'backend', 'server', t('Java 业务后端', 'Java backend'),
        t('权限、业务记录、只读执行', 'Access, records, read-only SQL'), 1, 1, [access, records, jdbc]),
      component('ai', 'backend', 'brain', t('Python AI 服务', 'Python AI service'),
        t('检索、业务规划与语义复核', 'Retrieval, plans, semantic review'), 2, 1,
        [vectors, resolution, ref(python + 'query/planning.py', 726, 785)]),
      component('mysql', 'database', 'database', t('平台 MySQL', 'Platform MySQL'),
        t('治理修订、会话与审计', 'Revisions, history and audit'), 0, 0, [records, ref(mapper, 105, 119)]),
      component('oss', 'cloud', 'bucket', t('对象存储 OSS', 'Object storage · OSS'),
        t('业务说明附件原件', 'Source attachments'), 0, 1, [objects]),
      component('source', 'database', 'database', t('企业业务库', 'Business databases'),
        'MySQL / PostgreSQL', 0, 2, [jdbc, ref('docs/architecture/存储与会话状态.md', 17, 17)]),
      component('redis', 'database', 'cache', 'Redis',
        t('登录会话、队列与检查点', 'Sessions, queues and checkpoints'), 1, 2, [sessions, queue, checkpoint]),
      component('milvus', 'database', 'search', 'Milvus',
        t('已发布知识的向量索引', 'Published knowledge index'), 2, 0, [vectors]),
      component('model', 'cloud', 'ai', t('已配置的模型服务', 'Model services'),
        t('向量化、重排与生成', 'Embedding, reranking, generation'), 2, 2, [inference, embedding, ref(python + 'query/workflow.py', 197, 210)]),
    ],
    connections: [
      { from: 'web', to: 'backend', label: 'HTTP / SSE', variant: 'emphasis',
        citations: [ref('frontend/src/shared/api.ts', 110, 123), ref(frontend + 'workbenchStream.ts', 67, 75)] },
      { from: 'backend', to: 'ai', label: t('内部 HTTP', 'Internal HTTP'), variant: 'emphasis',
        citations: [ref(java + 'query/service/QueryModels.java', 1057, 1068), ref(python + 'query/api.py', 136, 144)] },
      { from: 'ai', to: 'backend', label: t('调用回执', 'Receipts'),
        citations: [ref(python + 'adapters/model_receipts.py', 93, 117)] },
      { from: 'backend', to: 'mysql', label: t('业务持久化', 'Persist records'), citations: [ref(mapper, 105, 119), ref(mapper, 250, 257)] },
      { from: 'backend', to: 'oss', label: t('读写附件', 'Attachments'), citations: [objects] },
      { from: 'backend', to: 'source', label: t('只读 JDBC', 'Read-only JDBC'), variant: 'security', citations: [jdbc, gate] },
      { from: 'backend', to: 'redis', label: t('登录会话', 'Sessions'), citations: [sessions, ref('docs/architecture/存储与会话状态.md', 12, 12)] },
      { from: 'ai', to: 'milvus', label: t('向量检索', 'Vector search'), citations: [vectors] },
      { from: 'ai', to: 'redis', label: t('队列与检查点', 'Queue and checkpoints'), citations: [queue, checkpoint] },
      { from: 'ai', to: 'model', label: t('调用获准模型', 'Model calls'), citations: [inference, embedding] },
    ],
  };
}

/**
 * 取数流程保留澄清回路、两类拒绝和独立的语义复核，知识答复在 README 正文另行说明。
 */
function workflow(t) {
  const wait = ref(mapper, 183, 202);
  const clarification = ref(python + 'query/clarification.py', 117, 171);
  const semantic = ref(python + 'query/planning.py', 775, 825);
  const checks = ref(java + 'query/service/QueryReviews.java', 16, 48);
  const answer = ref(frontend + 'QueryAnswer.tsx', 248, 293);

  return {
    schema_version: 2,
    diagram_type: 'workflow',
    title: t('数据查询与执行条件', 'Data queries and execution checks'),
    legend: { entries: {
      frontend: { label: t('用户界面', 'User UI') },
      backend: { label: t('服务逻辑', 'Service logic') },
      security: { label: t('安全检查', 'Policy') },
    } },
    layout: { mode: 'auto' },
    lanes: [
      { id: 'ui', label: t('用户与工作台', 'Workbench') },
      { id: 'python', label: t('Python · 业务语义', 'Python · Semantics') },
      { id: 'java', label: t('Java · 受控执行', 'Java · Execution') },
      { id: 'stop', label: t('停止路径', 'Stop paths'), variant: 'exception' },
    ],
    mainPath: ['ask', 'authorize', 'understand', 'validate', 'review', 'execute', 'answer'],
    nodes: [
      { id: 'ask', lane: 'ui', type: 'frontend', icon: 'person', label: t('提交问题', 'Ask a question'),
        sublabel: t('选择一个数据源', 'Choose one source'), sources: [request] },
      { id: 'clarify', lane: 'ui', type: 'frontend', icon: 'edit', label: t('补充条件', 'Clarify'),
        sublabel: t('继续同一轮次', 'Continue the same turn'), sources: [wait, request] },
      { id: 'answer', lane: 'ui', type: 'frontend', icon: 'chart', label: t('查看结果', 'Show results'),
        sublabel: t('数据、统计口径及依据', 'Data and calculation basis'), sources: [delivery, answer] },
      { id: 'understand', lane: 'python', type: 'backend', icon: 'brain', label: t('理解与规划', 'Interpret and plan'),
        sublabel: t('检索知识、核验口径', 'Retrieve, verify definitions'), sources: [search, resolution, ref(python + 'query/workflow.py', 267, 301)] },
      { id: 'review', lane: 'python', type: 'backend', icon: 'search', label: t('独立语义复核', 'Semantic review'),
        sublabel: t('对照原问与实际计划', 'Match plan to intent'), sources: [semantic, review, checks] },
      { id: 'authorize', lane: 'java', type: 'security', icon: 'key', label: t('核对访问权限', 'Check access'),
        sublabel: t('要求当前用户获准', 'Verify user permission'), sources: [access, worker(208, 217)] },
      { id: 'validate', lane: 'java', type: 'security', icon: 'filter', label: t('编译并校验 SQL', 'Compile and check SQL'),
        sublabel: t('协议及输出限制', 'Protocol and output limits'), sources: [compile, worker(498, 518)] },
      { id: 'execute', lane: 'java', type: 'backend', icon: 'database', label: t('只读执行', 'Read-only execution'),
        sublabel: t('Python 语义复核通过', 'Python review passed'), sources: [checks, gate, jdbc] },
      { id: 'denied', lane: 'stop', type: 'security', icon: 'lock', label: t('拒绝请求', 'Reject request'),
        sublabel: t('无数据源权限', 'No source access'), sources: [access] },
      { id: 'blocked', lane: 'stop', type: 'security', icon: 'stop', label: t('停止执行', 'Stop execution'),
        sublabel: t('校验或复核未通过', 'A check failed'), sources: [compile, review] },
    ],
    edges: [
      { from: 'ask', to: 'authorize', label: t('提交', 'Submit'), variant: 'emphasis', citations: [request, access] },
      { from: 'authorize', to: 'understand', label: t('有权限', 'Allowed'), variant: 'emphasis', citations: [worker(208, 217), search] },
      { from: 'understand', to: 'validate', label: t('计划就绪', 'Plan ready'), variant: 'emphasis', citations: [worker(435, 457), compile] },
      { from: 'validate', to: 'review', label: t('已编译', 'Compiled'), variant: 'emphasis', citations: [review] },
      { from: 'review', to: 'execute', label: t('复核通过', 'Approved'), variant: 'emphasis', citations: [checks, gate] },
      { from: 'execute', to: 'answer', label: t('交付前核权', 'Recheck access'), variant: 'emphasis', citations: [delivery, answer] },
      { from: 'authorize', to: 'denied', label: t('无权限', 'Denied'), role: 'error', variant: 'security', citations: [access] },
      { from: 'understand', to: 'clarify', label: t('条件不明', 'Needs detail'), role: 'branch', variant: 'dashed', citations: [resolution, wait] },
      { from: 'clarify', to: 'understand', label: t('补答', 'Reply'), role: 'return', variant: 'dashed', citations: [request, wait, clarification] },
      { from: 'validate', to: 'blocked', label: t('无效计划', 'Invalid'), role: 'error', variant: 'security', citations: [compile] },
      { from: 'review', to: 'blocked', label: t('未通过', 'Rejected'), role: 'error', variant: 'security', citations: [review] },
    ],
  };
}

/**
 * 将双语声明写成独立原生图源，严格核实每张图后导出跟随宿主主题的 SVG。
 */
function build(folder, name, language, create) {
  const directory = join(folder, name);
  mkdirSync(directory);
  const { title, legend, ...diagram } = create((zh, en) => language === 'en' ? en : zh);
  const candidate = join(directory, 'candidate.json');
  const html = join(directory, name + '.html');
  const svg = join(directory, name + '.svg');
  const meta = {
    title, locale: language, repository, legend,
    quality_profile: 'showcase',
    output: relative(root, html).split(sep).join('/'),
  };
  writeFileSync(candidate, JSON.stringify({ ...diagram, meta }, null, 2) + '\n');

  // 原生图、来源和浏览器验证必须全部通过，失败时保留原有 README 资源。
  const report = execFileSync(process.execPath, [archify, 'finalize', diagram.diagram_type, candidate, html,
    '--repo-root', root, '--quality', 'showcase', '--json'], { cwd: root, encoding: 'utf8' });
  const receipt = JSON.parse(report);
  if (!receipt.ok || receipt.repositoryReferences?.status !== 'verified'
    || receipt.repositoryReferences.revision !== repository.revision) {
    // 不接受缺少仓库证据或固定到其他代码版本的导出。
    throw new Error(name + ' 的源码依据没有通过核验');
  }
  console.log(report.trim());
  execFileSync(process.execPath, [exporter, html, svg, 'auto'], { cwd: root, stdio: 'inherit' });
  return svg;
}

// 输出隔离各次交付回执，四图通过后再一起更新仓库资源。
const output = join(root, 'output/diagrams/readme');
mkdirSync(output, { recursive: true });
const folder = mkdtempSync(join(output, 'build-'));
console.log(folder);
const files = [];
for (const [name, create] of [['system-architecture', architecture], ['query-workflow', workflow]]) {
  // 中英文结构相同，入口文档继续引用各自的固定路径。
  files.push(build(folder, name, 'zh-CN', create), build(folder, name + '.en', 'en', create));
}
for (const file of files) {
  // 清除导出样式行末的多余空白，保留 SVG 字形、主题与许可证元数据。
  const image = readFileSync(file, 'utf8').replace(/[ \t]+$/gm, '');
  writeFileSync(join(root, 'docs/assets', basename(file)), image);
}
