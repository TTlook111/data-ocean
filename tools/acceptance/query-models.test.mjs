import assert from 'node:assert/strict';
import test from 'node:test';
import { probeAssignments } from './query-models.mjs';

/**
 * 三个生成节点共用一个修订，向量检索需要独立修订。
 */
function fixture(outcome) {
  const calls = [];
  return {
    calls,
    async ok(path, options) {
      // 两个目录读取均不触发外部调用。
      if (path === '/models/nodes') {
        return ['intent', 'sql-generate', 'sql-semantic-check', 'rag-embedding'].map(code => ({
          code, modelId: code === 'rag-embedding' ? '2' : '1', connected: true,
        }));
      }
      if (path === '/models/options') {
        return [{ id: '1', revisionId: '10', enabled: true }, { id: '2', revisionId: '22', enabled: true }];
      }
      assert.equal(options.method, 'POST');
      calls.push(path);
      return outcome;
    },
  };
}

test('实际修订分别核对，每个修订只测一次', async () => {
  // 不把某个生成节点的成功当作向量连接成功。
  const client = fixture({ passed: true });
  assert.equal((await probeAssignments(client)).revisions, 2);
  assert.deepEqual(client.calls, ['/models/1/connection-tests/10', '/models/2/connection-tests/22']);
});

test('存活但提供方不可达时阻断问数验收，未知原因不回显', async () => {
  // 检查控制台和报告只能收到受控诊断。
  const failure = fixture({ passed: false, failureCode: 'MODEL_RESULT_UNKNOWN' });
  await assert.rejects(probeAssignments(failure), /intent.*MODEL_RESULT_UNKNOWN/);
  assert.equal(failure.calls.length, 1);
  const unsafe = fixture({ passed: false, failureCode: 'private-response' });
  await assert.rejects(probeAssignments(unsafe), /MODEL_TEST_UNAVAILABLE/);
});
