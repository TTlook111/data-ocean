import { renderHook } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { useOverviewMotion } from '../../../src/modules/overview/overviewMotion';

/**
 * 后台普通回读不改变播放轮次，手动刷新和范围切换分别重播。
 */
it('按已有图表顺序安排绘制并仅在新轮次重播', () => {
  const { result, rerender } = renderHook(({ scope, replay }) => useOverviewMotion(scope, replay), {
    initialProps: { scope: 'recent', replay: 0 },
  });
  expect(result.current.takeDelay('主图')).toBe(0);
  expect(result.current.takeDelay('次图')).toBe(110);
  rerender({ scope: 'recent', replay: 0 });
  expect(result.current.takeDelay('主图')).toBeUndefined();
  rerender({ scope: 'recent', replay: 1 });
  expect(result.current.takeDelay('主图')).toBe(0);
  rerender({ scope: 'other', replay: 1 });
  expect(result.current.takeDelay('主图')).toBe(0);
});

/**
 * 同页区间读数不回传给发起图，也不受其他图退出焦点干扰。
 */
it('跨图传递完整统计区间并在发起图离开时清理', () => {
  const { result } = renderHook(() => useOverviewMotion('recent', 0));
  const first = vi.fn();
  const second = vi.fn();
  const range = { fromDate: '2026-11-23', toDate: '2026-11-29' };
  const { subscribe, select, clear } = result.current.readings;
  const unsubscribe = subscribe('first', first);
  subscribe('second', second);

  select('first', range);
  select('first', { ...range });
  expect(first).not.toHaveBeenCalled();
  expect(second).toHaveBeenCalledExactlyOnceWith(range);
  clear('second');
  expect(second).toHaveBeenCalledTimes(1);
  unsubscribe();
  expect(second).toHaveBeenLastCalledWith(undefined);
});
