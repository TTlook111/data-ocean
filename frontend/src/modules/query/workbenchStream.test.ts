import { QueryClient } from '@tanstack/react-query';
import { afterEach, expect, it, vi } from 'vitest';
import { subscribeQueryProgress } from './workbenchStream';
import { turnKey } from './workbenchRefresh';

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

/**
 * 真实 EventTarget 事件覆盖连接健康、重复回放、断线托底和原生永久关闭后的重连。
 */
it('健康连接跳过同版本回放，关闭的传输重新连接，切换后丢弃迟到事件', () => {
  vi.useFakeTimers();
  class Channel extends EventTarget {
    static opened: Channel[] = [];
    readyState = 0;
    constructor() {
      super();
      Channel.opened.push(this);
    }
    close() {
      this.readyState = 2;
    }
  }
  vi.stubGlobal('EventSource', Channel);
  const cache = new QueryClient();
  const key = turnKey('s', 'a');
  const row = {
    id: 'a',
    sourceId: 's',
    runVersion: 1,
    state: 'EXECUTING',
    executionState: 'UNKNOWN',
    cancelRequested: false,
    updatedAt: 'at',
    explanation: null,
  };
  cache.setQueryData(key, row);
  const read = vi.spyOn(cache, 'invalidateQueries'),
    health = vi.fn();
  const stop = subscribeQueryProgress(cache, 's', 'a', 1, () => true, health);
  const first = Channel.opened[0];
  first.readyState = 1;
  first.dispatchEvent(new Event('open'));
  first.dispatchEvent(
    new MessageEvent('query.updated', {
      data: JSON.stringify({ ...row, explanationRevision: null, explanationStatus: null }),
    }),
  );
  expect(health).toHaveBeenLastCalledWith(true);
  expect(read).not.toHaveBeenCalled();
  first.readyState = 0;
  first.dispatchEvent(new Event('error'));
  expect(health).toHaveBeenLastCalledWith(false);
  expect(read).toHaveBeenCalledTimes(1);
  vi.advanceTimersByTime(5000);
  expect(Channel.opened).toHaveLength(1);
  first.readyState = 2;
  first.dispatchEvent(new Event('error'));
  vi.advanceTimersByTime(3000);
  expect(Channel.opened).toHaveLength(2);
  const next = Channel.opened[1];
  next.readyState = 1;
  next.dispatchEvent(new Event('open'));
  expect(health).toHaveBeenLastCalledWith(true);
  stop();
  const count = read.mock.calls.length;
  first.dispatchEvent(new Event('query.updated'));
  next.dispatchEvent(new Event('error'));
  vi.advanceTimersByTime(30000);
  expect(read).toHaveBeenCalledTimes(count);
  expect(Channel.opened).toHaveLength(2);
  cache.clear();
});
