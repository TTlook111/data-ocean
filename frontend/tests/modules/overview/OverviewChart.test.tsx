import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { OverviewChart } from '../../../src/modules/overview/OverviewChart';
import { useOverviewMotion } from '../../../src/modules/overview/overviewMotion';
import type { DashboardSeries } from '../../../src/modules/overview/types';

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
    resize: vi.fn(),
    containPixel: vi.fn().mockReturnValue(true),
    convertFromPixel: vi.fn().mockReturnValue(2),
    convertToPixel: vi.fn(() => NaN),
  };
  init.mockReturnValueOnce(chart);
  return chart;
}

afterEach(() => {
  // 释放未消费的模拟初始化，避免失败场景污染下一例。
  init.mockReset();
  vi.unstubAllGlobals();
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

/** 堆叠峰值标在该日期最后一项有量的序列上，未知用量不能当成零。 */
it('按日区分未知用量与真实零值，相同峰值只标第一次', async () => {
  const chart = engine();
  const buckets = [
    { ...points[0], failed: null },
    { ...points[1], success: 0, failed: 0 },
    { ...points[2], success: 1600, failed: 0 },
    { fromDate: '2026-01-04', toDate: '2026-01-04', success: 1200, failed: 400 },
  ];
  render(
    <OverviewChart
      title="用量"
      series={[{ ...series[0], peakColor: '#fff' }, series[1]]}
      points={buckets}
      stacked
    />,
  );
  await waitFor(() => expect(chart.setOption).toHaveBeenCalled());
  const { series: bars, xAxis, yAxis } = chart.setOption.mock.calls[0][0];
  expect(bars[0].data).toEqual([null, 0, 1600, 1200]);
  expect(xAxis.axisLabel.formatter('2026-01-01', 0)).toBe('01/01\n用量未知');
  expect(xAxis.axisLabel.formatter('2026-01-02', 1)).toBe('01/02');
  expect(yAxis.axisLabel.formatter(1200)).toBe('1.2k');
  expect(yAxis.axisLabel.formatter(92)).toBe('92');
  expect(bars[0].label.show).toBe(true);
  expect(bars[1].label.show).toBe(false);
  expect(bars[0].itemStyle.color({ dataIndex: 2 })).toBe('#fff');
  expect(bars[0].label.formatter({ dataIndex: 2 })).toBe('1,600');
  expect(bars[0].label.formatter({ dataIndex: 3 })).toBe('');
});

/** 分类点图的纵轴是指标，不对应时间。排行图的横轴为模型消耗。 */
it('点图保留空值位置，排行单位与读数组合一致', async () => {
  const instance = engine();
  const { rerender } = render(
    <OverviewChart title="进度" series={series} points={[points[0]]} dots />,
  );
  await waitFor(() => expect(instance.setOption).toHaveBeenCalled());
  const dots = instance.setOption.mock.calls[0][0];
  expect(dots.yAxis.data).toEqual(['成功', '失败']);
  expect(dots.series[0].data[0].value).toEqual(['-', 0]);
  expect(dots.series[0].label.formatter(dots.series[0].data[1])).toBe('0');
  rerender(
    <OverviewChart title="排行" series={series} points={[{ ...points[2], success: 1520 }]} rank />,
  );
  await waitFor(() => expect(instance.setOption).toHaveBeenCalledTimes(2));
  const rank = instance.setOption.mock.calls[1][0];
  expect(rank.yAxis.data).toEqual(['成功', '失败']);
  expect(rank.series[0].label.formatter(rank.series[0].data[0])).toBe('1,520');
  expect(rank.tooltip.valueFormatter(1520)).toBe('1,520 Token');
});

it('鼠标只在绘图区联动，移出坐标轴和画布都收起对照读数', async () => {
  const main = engine();
  const other = engine();
  render(<LinkedTrends />);
  const group = screen.getByRole('group', { name: /调用结果/ });
  await waitFor(() => expect(other.setOption).toHaveBeenCalled());
  const line = main.setOption.mock.calls[0][0].series[0];
  expect(line.symbolSize(0, { dataIndex: 1 })).toBe(0);
  expect(line.symbolSize(5, { dataIndex: 2 })).toBe(6);
  fireEvent.pointerMove(group, { clientX: 12, clientY: 16, pointerType: 'touch' });
  expect(main.containPixel).not.toHaveBeenCalled();
  fireEvent.pointerMove(group, { clientX: 21, clientY: 15, pointerType: 'mouse' });
  expect(other.dispatchAction).toHaveBeenCalledWith({
    type: 'showTip',
    seriesIndex: 0,
    dataIndex: 1,
  });
  main.containPixel.mockReturnValueOnce(false);
  fireEvent.pointerMove(group, { clientX: -1, clientY: 0, pointerType: 'mouse' });
  expect(other.dispatchAction).toHaveBeenCalledWith({ type: 'hideTip' });
  other.dispatchAction.mockClear();
  fireEvent.pointerMove(group, { clientX: 21, clientY: 15, pointerType: 'mouse' });
  fireEvent.pointerLeave(group);
  expect(other.dispatchAction).toHaveBeenCalledWith({ type: 'hideTip' });
});

/** 播放期间缩放窗口或切换减弱动态效果时应直接到达终态，移除计时器与订阅。 */
it('仅在尺寸发生变化时重排，偏好切换立即终止剩余绘制', async () => {
  const resize: Array<() => void> = [];
  const media = { matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() };
  vi.stubGlobal('matchMedia', () => media);
  vi.stubGlobal(
    'ResizeObserver',
    class {
      constructor(notify: () => void) {
        resize.push(notify);
      }
      observe = vi.fn();
      disconnect = vi.fn();
    },
  );
  const first = engine();
  const second = engine();
  const { unmount } = render(<LinkedTrends />);
  await waitFor(() => expect(second.setOption).toHaveBeenCalled());
  const element = init.mock.calls[0][0];
  resize[0]();
  expect(first.resize).not.toHaveBeenCalled();
  Object.defineProperty(element, 'clientWidth', { value: 720 });
  resize[0]();
  expect(first.resize).toHaveBeenCalledOnce();
  expect(first.setOption.mock.calls.at(-1)![0].animation).toBe(false);
  expect(element.dataset.overviewDrawing).toBeUndefined();
  media.matches = true;
  for (const [, listener] of media.addEventListener.mock.calls) listener();
  expect(second.setOption.mock.calls.at(-1)![0].animation).toBe(false);
  expect(init.mock.calls[1][0].dataset.overviewDrawing).toBeUndefined();
  unmount();
  expect(media.removeEventListener).toHaveBeenCalledTimes(2);
});
