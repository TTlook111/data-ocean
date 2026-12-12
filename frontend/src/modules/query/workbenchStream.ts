import type { QueryClient } from '@tanstack/react-query';
import { activeState, explaining } from './QueryAnswer';
import type { Snapshot } from './types';
import { turnKey, turnSnapshot, type TurnRead } from './workbenchRefresh';

/**
 * 服务端进度不包含结构化结果，只有通过当前核权的说明正文可直接交付。
 */
type QueryUpdate = Pick<
  Snapshot,
  'id' | 'runVersion' | 'state' | 'executionState' | 'cancelRequested' | 'updatedAt'
> & {
  /** 结果说明本次推送所属的修订。 */
  explanationRevision: number | null;
  /** 该修订当前的生成进度。 */
  explanationStatus: string | null;
  /** 本次推送允许展示的说明正文。 */
  explanationText: string | null;
};

/**
 * 订阅当前轮次。原生自动重连期间由详情轮询托底，永久关闭的传输按退避重建。
 */
export function subscribeQueryProgress(
  cache: QueryClient,
  source: string,
  id: string,
  revision: number,
  isCurrent: () => boolean,
  connected: (healthy: boolean) => void,
) {
  const key = turnKey(source, id);
  let stream: EventSource | undefined;
  let retry: ReturnType<typeof setTimeout> | undefined;
  let delay = 3000;
  let disposed = false;

  /**
   * 停止已离开或已结束的订阅，迟到原事件不能唤起回读。
   */
  function close() {
    stream?.close();
    stream = undefined;
    connected(false);
  }

  /**
   * 无法由事件还原的新状态一律走单轮详情，不触发用户命令。
   */
  function read(cancelRefetch = true) {
    void cache.invalidateQueries({ queryKey: key, exact: true }, { cancelRefetch });
  }

  /**
   * 仅在原生连接已永久关闭时补一次重连，连续失败逐步降低尝试频率。
   */
  function reconnect() {
    close();
    retry = setTimeout(connect, delay);
    delay = Math.min(delay * 2, 30000);
  }

  /**
   * 只有当前窗的这一条实际连接才可标记健康或更新答案。
   */
  function connect() {
    if (disposed || !isCurrent()) return;
    let channel: EventSource;
    try {
      channel = new EventSource('/api/v1/query/requests/' + id + '/events');
    } catch {
      // 构造失败也继续由当前轮详情回读。
      reconnect();
      return;
    }
    stream = channel;
    /**
     * 仅当前轮次最近建立的连接仍可更新页面。
     */
    const current = () => !disposed && stream === channel && isCurrent();
    /**
     * 有效连接恢复后重置重连等待时间，并停止断线期间的轮询。
     */
    const opened = () => {
      if (current()) {
        delay = 3000;
        connected(true);
      }
    };
    /**
     * 过滤其他轮次、过期执行代次和旧解释修订，缺少可信状态时回读详情。
     */
    const update = (event: Event) => {
      if (!current()) return;
      opened();
      let next: QueryUpdate | null = null;
      if (event instanceof MessageEvent && typeof event.data === 'string') {
        try {
          next = JSON.parse(event.data) as QueryUpdate | null;
        } catch {
          /* 无效事件由详情恢复。 */
        }
      }
      if (!next || typeof next.state !== 'string' || !Number.isInteger(next.runVersion)) {
        read();
        return;
      }
      const cached = cache.getQueryState<TurnRead>(key);
      const snapshot = turnSnapshot(cached?.data);
      if (
        next.id !== id ||
        (snapshot && next.runVersion < snapshot.runVersion) ||
        (next.explanationRevision ?? 1) <
          Math.max(revision, snapshot?.explanation?.revision ?? 1) ||
        (snapshot &&
          next.runVersion === snapshot.runVersion &&
          next.updatedAt &&
          Date.parse(next.updatedAt) < Date.parse(snapshot.updatedAt))
      ) {
        // 迟到的旧代次、旧修订或旧进度既不能覆盖答复，也不能结束新订阅。
        return;
      }
      if (
        !activeState(next.state) &&
        next.explanationStatus !== 'QUEUED' &&
        next.explanationStatus !== 'GENERATING'
      ) {
        close();
      }
      const text = next.explanationText;
      if (
        next.explanationStatus === 'COMPLETED' &&
        typeof text === 'string' &&
        text.trim() &&
        cached?.status === 'success' &&
        snapshot?.result &&
        snapshot.sourceId === source &&
        snapshot.runVersion === next.runVersion &&
        snapshot.explanation?.revision === next.explanationRevision &&
        snapshot.explanation &&
        explaining(snapshot)
      ) {
        // 保留已核实的当前结果，旧详情响应不能覆盖同修订的完成事件。
        void cache.cancelQueries({ queryKey: key, exact: true }, { revert: false });
        const result: Snapshot = {
          ...snapshot,
          explanation: { ...snapshot.explanation, status: 'COMPLETED', text },
        };
        cache.setQueryData(key, result);
        return;
      }
      if (
        snapshot &&
        next.runVersion === snapshot.runVersion &&
        next.updatedAt === snapshot.updatedAt &&
        next.state === snapshot.state &&
        next.executionState === snapshot.executionState &&
        next.cancelRequested === snapshot.cancelRequested &&
        (next.explanationRevision ?? null) === (snapshot.explanation?.revision ?? null) &&
        (next.explanationStatus ?? null) === (snapshot.explanation?.status ?? null)
      ) {
        // 首次通知和重连回放已与详情一致，跳过同一版本。
        return;
      }
      read();
    };
    channel.addEventListener('query.updated', update);
    channel.addEventListener('open', opened);
    channel.addEventListener('error', () => {
      if (!current()) return;
      connected(false);
      read(false);
      if (channel.readyState === 2) reconnect();
    });
  }
  connect();
  return () => {
    // 卸载与切换均取消本轮退避和传输，恢复留给新轮次。
    disposed = true;
    clearTimeout(retry);
    close();
  };
}
