import { IdentityClient } from './iam-client.mjs';
import { developmentPassword } from './iam-fixtures.mjs';

/**
 * 登录已指定的隔离服务，连接测试仅使用已保存的模型配置和合成输入。
 */
export async function checkQueryModels(java) {
  const client = new IdentityClient(java);
  try {
    // 只通过现有配置读取和连接测试权限办理，报告不包含登录或模型参数。
    await client.login('admin', developmentPassword);
  } catch {
    // 不把 HTTP 响应或会话信息透传到部署报告。
    throw new Error('无法登录隔离服务核对问数模型');
  }
  return probeAssignments(client);
}

/**
 * 核对问题理解、向量检索、生成与语义复核。已分配的输出复核也按实际修订检查。
 */
export async function probeAssignments(client) {
  const required = ['intent', 'rag-embedding', 'sql-generate', 'sql-semantic-check'];
  const revisions = new Map();
  let nodes;
  let models;
  try {
    // 批量获取可披露的当前节点及模型修订，不获取或复制模型凭据。
    nodes = await client.ok('/models/nodes');
    models = await client.ok('/models/options');
  } catch {
    throw new Error('无法读取问数节点或模型目录');
  }
  if (nodes.some(node => node.code === 'output-meaning' && node.modelId)) {
    // 受限制来源还需要输出复核，该节点未分配时由具体来源资格和真实问数验收判定。
    required.push('output-meaning');
  }
  for (const code of required) {
    // 每个已分配的确切修订只发送一次合成连接测试。
    const node = nodes.find(item => item.code === code);
    const model = models.find(item => item.id === node?.modelId);
    if (!node?.connected || !model?.enabled || !model.revisionId) {
      throw new Error(`问数节点 ${code} 缺少可用模型`);
    }
    const key = `${model.id}/connection-tests/${model.revisionId}`;
    const codes = revisions.get(key) ?? [];
    codes.push(code);
    revisions.set(key, codes);
  }
  for (const [target, codes] of revisions) {
    // 只向同一个平台 API 发送指令，实际外发由部署环境内的 Python 适配器执行。
    let result;
    try {
      result = await client.ok('/models/' + target, { method: 'POST' });
    } catch {
      throw new Error(`问数节点 ${codes.join('、')} 的连接测试未完成`);
    }
    if (result?.passed !== true || result.failureCode) {
      // 只输出已有的受控故障分类，未知返回不作为成功凭据。
      const allowed = ['MODEL_AUTH', 'MODEL_RATE_LIMIT', 'MODEL_FORMAT', 'MODEL_RESULT_UNKNOWN'];
      const reason = allowed.includes(result?.failureCode) ? result.failureCode : 'MODEL_TEST_UNAVAILABLE';
      throw new Error(`问数节点 ${codes.join('、')} 连接测试未通过（${reason}）`);
    }
  }
  return { nodes: required, revisions: revisions.size };
}
