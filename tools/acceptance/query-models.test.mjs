import assert from 'node:assert/strict';
import test from 'node:test';
import { probeAssignments } from './query-models.mjs';

/**
 * 问题理解和语义复核共用一个修订，向量检索需要独立修订。
 */
function fixture(outcome, disabled) {
  const calls = [];
  return {
    // 只统计实际连接测试，目录查询单独响应。
    calls,

    /**
     * 用固定修订模拟管理接口，保留调用顺序以核对防重和失败中止。
     */
    async ok(path, options) {
      if (path === '/models/nodes') {
        // 只配置当前问数需要的节点，缺少旧提案模型不应阻断验收。
        return ['intent', 'sql-semantic-check', 'rag-embedding'].map(code => ({
          code,
          modelId: code === 'rag-embedding' ? '2' : '1',
          connected: code !== disabled,
        }));
      }
      if (path === '/models/options') {
        // 选项中的模型编号与修订编号有意不同，避免混用时仍能通过。
        return [
          { id: '1', revisionId: '10', enabled: true },
          { id: '2', revisionId: '22', enabled: true },
        ];
      }
      // 写请求只记录相对路径，不发起任何真实连接。
      assert.equal(options.method, 'POST');
      calls.push(path);
      return outcome;
    },
  };
}

/**
 * 对照连接测试路径核实共享修订去重，同时保留独立向量模型的检查。
 */
test('实际修订分别核对，每个修订只测一次', async () => {
  // 不把某个生成节点的成功当作向量连接成功。
  const client = fixture({ passed: true });
  assert.deepEqual(await probeAssignments(client), {
    nodes: ['intent', 'rag-embedding', 'sql-semantic-check'],
    revisions: 2,
  });
  assert.deepEqual(client.calls, ['/models/1/connection-tests/10', '/models/2/connection-tests/22']);
});

/**
 * 语义复核仍是必需节点，缺少分配时不得发出其他模型的连接测试。
 */
test('语义复核不可用时在外发前停止', async () => {
  // 即使问题理解使用相同修订，也不能代替语义复核的节点资格。
  const client = fixture({ passed: true }, 'sql-semantic-check');
  await assert.rejects(probeAssignments(client), /sql-semantic-check/);
  assert.deepEqual(client.calls, []);
});

/**
 * 首个修订失败时停止后续检查，对未识别的诊断只保留安全错误码。
 */
test('存活但提供方不可达时阻断问数验收，未知原因不回显', async () => {
  // 检查控制台和报告只能收到受控诊断。
  const failure = fixture({ passed: false, failureCode: 'MODEL_RESULT_UNKNOWN' });
  await assert.rejects(probeAssignments(failure), /intent.*MODEL_RESULT_UNKNOWN/);
  assert.equal(failure.calls.length, 1);
  const unsafe = fixture({ passed: false, failureCode: 'private-response' });
  await assert.rejects(probeAssignments(unsafe), /MODEL_TEST_UNAVAILABLE/);
});
