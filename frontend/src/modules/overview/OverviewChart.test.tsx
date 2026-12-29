import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { OverviewChart } from './OverviewChart';
import { useOverviewMotion } from './overviewMotion';
import type { DashboardSeries } from './types';

// 只隔离图形引擎，组件仍负责键盘、联动、重绘和销毁。
const init = vi.hoisted(() => vi.fn());
vi.mock('echarts/core', () => ({ init, use: vi.fn() }));

const series: DashboardSeries<'success' | 'failed'>[] = [
  { measure: 'success', label: '成功', color: '#128' },
  { measure: 'failed', label: '失败', color: '#c12' },
];
const points = [
  { fromDate: '2026-01-01', toDate: '2026-01-01', success: null, failed: 0 },
  { fromDate: '2026-01-02', toDate: '2026-01-02', success: 0, failed: 4 },
  { fromDate: '2026-01-03', toDate: '2026-01-03', success: 5, failed: 3 },
];

/**
 * 每张图保留自己的事件订阅，不共享模拟实例。
 */
function engine() {
  const chart = {
    dispatchAction: vi.fn(),
    setOption: vi.fn(),
    on: vi.fn(),
    off: vi.fn(),
    dispose: vi.fn(),
    clear: vi.fn(),
    convertToPixel: vi.fn(() => NaN),
  };
  init.mockReturnValueOnce(chart);
  return chart;
}

afterEach(() => {
  // 释放未消费的模拟初始化，避免失败场景污染下一例。
  init.mockReset();
});

/**
 * 日期相同才联动；联动图缺少同日点时清除旧提示。
 */
function LinkedTrends() {
  const motion = useOverviewMotion('period', 0);
  return (
    <>
      <OverviewChart motion={motion} title="调用结果" series={series} points={points} />
      <OverviewChart motion={motion} title="耗时" series={series} points={points.slice(1)} />
    </>
  );
}

it('按日期联动长短不同的图，退出读数后清空提示并释放图形实例', async () => {
  const source = engine();
  const other = engine();
  const { unmount } = render(<LinkedTrends />);
  const chart = screen.getByRole('group', { name: /调用结果/ });
  await waitFor(() => expect(other.setOption).toHaveBeenCalled());
  fireEvent.keyDown(chart, { key: 'End' });
  expect(chart).toHaveTextContent('2026-01-03，成功 5，失败 3');
  expect(other.dispatchAction).toHaveBeenCalledWith({
    type: 'showTip',
    seriesIndex: 0,
    dataIndex: 1,
  });
  fireEvent.keyDown(chart, { key: 'Home' });
  expect(chart).toHaveTextContent('成功 —，失败 0');
  expect(other.dispatchAction).toHaveBeenCalledWith({ type: 'hideTip' });
  fireEvent.keyDown(chart, { key: 'Escape' });
  expect(chart).not.toHaveTextContent('2026-01-01');
  unmount();
  expect(source.dispose).toHaveBeenCalledOnce();
  expect(other.dispose).toHaveBeenCalledOnce();
});

it('读数为空不跳转，键盘和鼠标均使用当前结果，卸载时注销下钻监听', () => {
  const instance = engine();
  const onDrill = vi.fn();
  const { unmount } = render(
    <OverviewChart title="调用结果" series={series} points={points} onDrill={onDrill} />,
  );
  const chart = screen.getByRole('group', { name: /Enter/ });
  fireEvent.keyDown(chart, { key: 'ArrowRight' });
  fireEvent.keyDown(chart, { key: 'Enter' });
  expect(onDrill).not.toHaveBeenCalled();
  fireEvent.keyDown(chart, { key: 'ArrowRight' });
  fireEvent.keyDown(chart, { key: 'Enter' });
  expect(onDrill).toHaveBeenCalledWith('failed', points[1]);
  const read = instance.on.mock.calls[0][2];
  read({ seriesIndex: 0, dataIndex: 2 });
  read({ seriesIndex: 1, dataIndex: 0 });
  read({ seriesIndex: 8, dataIndex: 2 });
  expect(onDrill).toHaveBeenCalledTimes(2);
  expect(onDrill).toHaveBeenLastCalledWith('success', points[2]);
  unmount();
  expect(instance.off).toHaveBeenCalledWith('click', read);
});

it('环图按分类播报全期读数，离开后取消分类高亮', () => {
  const instance = engine();
  render(<OverviewChart title="结案类型" ring series={series} points={[points[2]]} />);
  const chart = screen.getByRole('group');
  fireEvent.keyDown(chart, { key: 'ArrowLeft' });
  expect(chart).toHaveTextContent('失败 3');
  expect(chart).not.toHaveTextContent('成功');
  expect(instance.dispatchAction).toHaveBeenCalledWith({
    type: 'highlight',
    seriesIndex: 0,
    dataIndex: 1,
  });
  fireEvent.blur(chart);
  expect(instance.dispatchAction).toHaveBeenLastCalledWith({ type: 'downplay', seriesIndex: 0 });
});

it('刷新使时间序列暂时清空时，回车不得打开上一次读数', () => {
  engine();
  const onDrill = vi.fn();
  const { rerender } = render(
    <OverviewChart title="结果" series={series} points={points} onDrill={onDrill} />,
  );
  const chart = screen.getByRole('group');
  fireEvent.keyDown(chart, { key: 'End' });
  rerender(<OverviewChart title="结果" series={series} points={[]} onDrill={onDrill} />);
  fireEvent.keyDown(chart, { key: 'Enter' });
  expect(onDrill).not.toHaveBeenCalled();
  expect(chart).not.toHaveTextContent('2026-01-03');
  rerender(
    <OverviewChart title="结果" series={series} points={points.slice(1)} onDrill={onDrill} />,
  );
  fireEvent.keyDown(chart, { key: 'Enter' });
  expect(onDrill).not.toHaveBeenCalled();
});
