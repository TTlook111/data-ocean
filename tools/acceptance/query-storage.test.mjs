import assert from 'node:assert/strict';
import test from 'node:test';
import { checkQueryStorage, checkWal } from './query-storage.mjs';

// 使用实际导出的指标名称，路径、节点与其他采样标签均不进入诊断。
const channel = 'milvus_wal_info{channel_name="example",node_id="3",wal_name="woodpecker"} 1';
const pressure = 'woodpecker_server_logstore_write_backpressure_state{node_id="3"}';

/**
 * 健康接口成功后仍需检查日志盘，任一节点的阻断均优先于其他正常或预警值。
 */
test('健康接口为 OK 时也能识别日志拒写', async t => {
  const calls = [];
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    // 测试中不向外部端点发送请求。
    assert.equal(options.redirect, 'error');
    calls.push(url);
    return new Response(
      url.endsWith('/healthz')
        ? 'OK'
        : [channel, pressure + ' 1', pressure.replace('"3"', '"4"') + ' 2'].join('\n'),
    );
  });
  const origin = 'http://127.0.0.1:9091';
  await assert.rejects(checkQueryStorage(origin), /日志已拒绝写入/);
  assert.deepEqual(calls, [origin + '/healthz', origin + '/metrics']);
});

/**
 * 预警、缺样和非法值不能等同于正常样本，也不能把其他 WAL 当作本地 Woodpecker。
 */
test('区分日志盘预警、状态不明和未使用 Woodpecker', () => {
  assert.throws(() => checkWal(channel + '\n' + pressure + ' 1'), /预警/);
  assert.throws(() => checkWal(channel), /未取得/);
  assert.throws(() => checkWal(channel + '\n' + pressure + ' NaN'), /无法确认/);
  assert.throws(() => checkWal('milvus_build_info 1'), /无法确认/);
  assert.equal(checkWal(channel.replace('woodpecker', 'rocksmq')).woodpeckerDisk, 'not_applicable');
  // 历史累计拒绝数在恢复后不会归零，只检查当前状态。
  const recovered = [
    channel,
    pressure + ' 0',
    'woodpecker_server_logstore_write_rejected_total 123',
  ];
  assert.equal(checkWal(recovered.join('\n')).woodpeckerDisk, 'normal');
});

/**
 * 确认网络异常和误接普通网页均终止检查，不把原始响应或异常内容写进报告。
 */
test('向量服务不可访问或返回错误页面时停止检查', async t => {
  const probe = t.mock.method(globalThis, 'fetch', async () => {
    // 模拟服务已退出的连接异常。
    throw new Error('internal detail');
  });
  const origin = 'http://127.0.0.1:9091';
  await assert.rejects(checkQueryStorage(origin), {
    message: 'Milvus /healthz 无法访问，请检查向量服务及管理端口',
  });
  probe.mock.mockImplementation(async () => new Response('<html>login</html>'));
  await assert.rejects(checkQueryStorage(origin), /健康响应异常/);
  assert.equal(probe.mock.callCount(), 2);
});
