import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { join, resolve } from 'node:path';

// 项目运行图与单独打开共用同一份离线页面。原生图和校验回执留在输出目录。
const root = resolve(import.meta.dirname, '..');
const flows = join(root, 'prototypes/flows');
const archify = process.env.ARCHIFY_BIN || join(homedir(), '.agents/skills/archify/bin/archify.mjs');
const diagrams = ['运行总览', '发布流程', '问数流程', '权限流程', '反馈流程'];

/**
 * 用文件实际字节绑定输入、原生图与最终页面，避免把阅读器扩展当成原生图的一部分。
 */
function digest(content) {
  return createHash('sha256').update(content).digest('hex');
}

/**
 * 仅在结构源、原生图和交付回执一致时嵌入样式及可选的问数节点详情。
 */
export function buildDiagram(name, extension) {
  const source = join(flows, name + '.json');
  const specification = readFileSync(source, 'utf8');
  const graph = JSON.parse(specification);
  const native = join(root, graph.meta.output);
  const css = readFileSync(join(flows, '运行图.css'), 'utf8');
  const interaction = readFileSync(join(flows, '运行图.js'), 'utf8');
  const extra = extension?.(graph, flows);

  if (!process.argv.includes('--reuse-graph')) {
    // 使用实际仓库验证每个节点的证据，布局失败时不改动现有页面。
    const result = execFileSync(
      process.execPath,
      [archify, 'deliver', graph.diagram_type, source, native, '--repo-root', root, '--quality', 'showcase', '--json'],
      { cwd: root, encoding: 'utf8' },
    );
    const delivery = JSON.parse(result);
    if (!delivery.ok || !delivery.evidence?.verified || delivery.validation.warnings) {
      // 未能核实源文件或有未解决的布局告警时停止生成。
      throw new Error(name + ' 的来源或布局校验失败');
    }
  }

  const receipt = JSON.parse(readFileSync(native.replace(/\.html$/, '.delivery.json'), 'utf8'));
  const html = readFileSync(native, 'utf8');
  if (
    receipt.status !== 'current' ||
    receipt.specification.sha256 !== digest(specification) ||
    receipt.artifact.sha256 !== digest(html)
  ) {
    // 修改结构源后必须重新生成，防止沿用旧图。
    throw new Error(name + ' 与原生图回执不一致');
  }

  // 复用原生阅读器的演示、路径、查找和导出，默认只显示一张图。
  const page = html
    .replace('<html ', '<html data-present="true" ')
    .replace('</head>', `<style>\n${css}</style>\n</head>`)
    .replace('</body>', `${extra?.html ?? ''}<script>\n${interaction}</script>\n</body>`)
    .replace(/^[ \t]+$/gm, '');
  if (
    !page.includes('<html data-present="true"') ||
    !page.includes(css) ||
    !page.includes(interaction) ||
    (extra && !page.includes(extra.html))
  ) {
    // 阅读器升级后如果挂载点发生变化，保留原有可用页面。
    throw new Error(name + ' 的阅读器模板已变化，请核对样式和节点扩展');
  }

  // 分别记录原生图、各项输入和离线页面的摘要。
  const proof = {
    // 已核实业务依据及几何布局的原生图。
    graph: receipt.artifact.sha256,
    // 当前结构源。
    source: receipt.specification.sha256,
    // 内嵌的单图展示样式。
    style: digest(css),
    // 选中节点时浮层的位置调整。
    interaction: digest(interaction),
    // 问数专用的逐步阅读及节点详情。
    ...extra?.proof,
    // 运行图入口实际加载的完整页面。
    page: digest(page),
  };
  writeFileSync(join(flows, name + '.html'), page, 'utf8');
  writeFileSync(join(flows, name + '.page-build.json'), JSON.stringify(proof, null, 2) + '\n');
  console.log(`${name}  ${graph.components.length} 个节点，${graph.connections.length} 条连线`);
}

// 默认重建五张图，也可用不含扩展名的图名只重建指定页面。
if (import.meta.main) {
  const requested = new Set(process.argv.slice(2));
  const reuse = requested.delete('--reuse-graph');
  for (const name of requested.size ? requested : diagrams) {
    // 只接受现有项目运行图，避免把其他文件当作生成目标。
    if (!diagrams.includes(name)) {
      // 不得把命令行传入的任意路径交给生成器。
      throw new Error('未知运行图 ' + name);
    }
    if (name === '问数流程') {
      // 复用既有问数构建入口，先核对九个步骤和各节点详情。
      const options = reuse ? ['--reuse-graph'] : [];
      execFileSync(process.execPath, ['tools/build-query-diagram.mjs', ...options], { cwd: root, stdio: 'inherit' });
    } else {
      // 其余图直接使用原生节点和连线。
      buildDiagram(name);
    }
  }
}
