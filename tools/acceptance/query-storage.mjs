/**
 * 只读取 Milvus 管理端口。日志和报告不保留响应正文、节点名或磁盘路径。
 */
async function readMilvus(origin, path) {
  try {
    // 禁止重定向，超时覆盖接收响应正文的过程。
    const response = await fetch(origin + path, {
      signal: AbortSignal.timeout(5000),
      redirect: 'error',
    });
    if (response.status === 200) {
      // 健康和指标分别检查，避免把登录页或错误代理当成存活。
      return await response.text();
    }
    await response.body?.cancel();
  } catch {
    // 连接异常仅保留检查阶段，不回显底层错误。
    throw new Error(`Milvus ${path} 无法访问，请检查向量服务及管理端口`);
  }
  throw new Error(`Milvus ${path} 未通过，请检查向量服务状态`);
}

/**
 * 核对本次采样的写入保护状态，不使用累计拒绝数判断已经恢复的服务。
 */
export function checkWal(metrics) {
  const states = [];
  const engines = new Set();
  for (const line of metrics.split('\n')) {
    // 只识别实际启用的 WAL 通道，指标注释和其他节点标识不写入结果。
    const wal =
      /^milvus_wal_info\{.*?\bwal_name="(rocksmq|woodpecker|pulsar|kafka)".*\}\s+1(?:\.0+)?\s*$/u.exec(
        line,
      );
    if (wal) engines.add(wal[1]);
    const state = /^woodpecker_server_logstore_write_backpressure_state(?:\{.*\})?\s+(\S+)/u.exec(
      line,
    );
    if (state) states.push(Number(state[1]));
  }
  if (states.includes(2)) {
    // 以实际日志服务的判定为准，避免在验收工具中另设磁盘阈值。
    throw new Error('Milvus 的 Woodpecker 日志已拒绝写入，请检查日志盘使用率和可用空间');
  }
  if (states.includes(1)) {
    // 预警期间也可能出现部分写入被拒，暂不发起零售问数。
    throw new Error('Milvus 的 Woodpecker 日志盘已预警，写入可能受限');
  }
  if (!engines.size || states.some(value => value !== 0)) {
    // 返回异常或没有实际通道时，不能据此确认服务已准备好。
    throw new Error('无法确认 Milvus 的 WAL 运行状态，请检查服务指标');
  }
  if (!states.length && engines.has('woodpecker')) {
    // 使用本地日志盘的 Woodpecker 必须有当前采样，缺失不等于正常。
    throw new Error('未取得 Woodpecker 日志盘状态，请核对存储模式与指标采集');
  }
  return { wal: [...engines], woodpeckerDisk: states.length ? 'normal' : 'not_applicable' };
}

/**
 * 由部署入口限定本机地址。此检查不调用模型、不创建集合，也不代表检索已通过。
 */
export async function checkQueryStorage(origin) {
  if ((await readMilvus(origin, '/healthz')).trim() !== 'OK') {
    // 排除错误服务在相同端口返回通用成功页面的情况。
    throw new Error('Milvus 健康响应异常');
  }
  return checkWal(await readMilvus(origin, '/metrics'));
}
