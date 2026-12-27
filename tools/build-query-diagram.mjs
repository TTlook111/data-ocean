import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { buildDiagram } from './build-flow-diagrams.mjs';

/**
 * 验证主线阅读顺序、补充和执行核实回路，避免已派发的 SQL 被画成可以重新生成。
 */
function validateQuery(graph, details) {
  const nodes = new Map();
  for (const node of graph.components) {
    // 图上的名称也是逐步阅读按钮的名称。
    nodes.set(node.id, node);
  }
  const path = details.mainPath;
  if (path.length !== 9 || new Set(path).size !== 9 || details.nodes.length !== nodes.size) {
    // 主线只有九步，其余分支也必须有一份详情。
    throw new Error('问数主线或节点详情数量与图不一致');
  }

  const edges = new Set();
  for (const { from, to } of graph.connections) {
    // 参数修正只可能来自尚未派发的计划编译。
    if (to === 'repair' && from !== 'generate') {
      // 执行失败、回执未知和说明失败均不能成为参数修正入口。
      throw new Error('执行后不能退回修正参数');
    }
    if ((from === 'definition' || from === 'unsupported') && path.includes(to)) {
      // 章节已交付或完整时间要求无法表达时，本轮不能回到 SQL 主线。
      throw new Error('知识答复与时间能力缺口必须在各自分支结束');
    }
    edges.add(from + '-' + to);
  }
  for (const [index, id] of path.entries()) {
    // 每一步沿同一行前进，逐步阅读不能跳过中间环节。
    const node = nodes.get(id);
    const prior = nodes.get(path[index - 1]);
    if (!node || (prior && (
      prior.pos[0] >= node.pos[0] || prior.pos[1] !== node.pos[1] || !edges.has(prior.id + '-' + id)
    ))) {
      // 步骤按钮依据同一顺序生成，避免与图中的实际路径相反。
      throw new Error('问数主线顺序或连线有误 ' + id);
    }
  }
  for (const edge of [
    'enrich-definition', 'understand-unsupported', 'enrich-end', 'semantic-end',
    'understand-clarify', 'generate-clarify', 'clarify-understand', 'clarify-timeout',
    'generate-repair', 'repair-generate', 'generate-output', 'output-security',
    'security-defer', 'defer-security', 'execute-reconcile', 'reconcile-answer', 'reconcile-end',
    'answer-explain', 'answer-issue', 'end-issue',
  ]) {
    // 分支取消、执行核实和说明重试必须保留各自出口。
    if (!edges.has(edge)) throw new Error('问数图缺少路径 ' + edge);
  }
  for (const detail of details.nodes) {
    // 取用并移除对应节点，同一节点重复出现也会失败。
    const node = nodes.get(detail.id);
    if (!node || !detail.input || !detail.output || !detail.rule) {
      // 面板不能用其他节点的说明兜底。
      throw new Error('节点详情缺失或重复 ' + detail.id);
    }
    detail.label = node.label;
    nodes.delete(detail.id);
  }
}

/**
 * 仅在选中节点时显示输入、输出和约束，流向由阅读器直接读取图中的连线。
 */
function queryPanel(graph, directory) {
  const source = readFileSync(join(directory, '问数节点详情.json'), 'utf8');
  const template = readFileSync(join(directory, '问数流程.template.html'), 'utf8');
  const details = JSON.parse(source);
  validateQuery(graph, details);
  const data = JSON.stringify(details).replaceAll('<', '\\u003c');
  return {
    // 固定模板只插入已校验的本地节点数据。
    html: template.replace('{{QUERY_DATA}}', data),
    // 独立记录扩展的两个来源，便于回查页面是否已重新生成。
    proof: {
      // 节点内容与逐步阅读的顺序。
      details: createHash('sha256').update(source).digest('hex'),
      // 阅读器中按需加载的详情布局。
      template: createHash('sha256').update(template).digest('hex'),
    },
  };
}

// 保留独立问数图的命令入口，与其余运行图复用构建和证据检查。
buildDiagram('问数流程', queryPanel);
