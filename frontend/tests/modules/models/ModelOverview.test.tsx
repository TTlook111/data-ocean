import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { ModelOverview } from '../../../src/modules/models/ModelOverview';
// 数据表和下钻使用实际统计面板，隔离图形引擎与请求。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));
vi.mock('../../../src/modules/overview/OverviewChart', () => ({ OverviewChart: () => null }));
afterEach(() => {
  vi.mocked(api).mockReset();
});
const first = {
  fromDate: '2026-12-01',
  toDate: '2026-12-01',
  input: null,
  output: null,
  tokens: null,
  succeeded: 0,
  failed: 0,
  uncertain: 1,
};
const last = {
  fromDate: '2026-12-02',
  toDate: '2026-12-02',
  input: 2048,
  output: 0,
  tokens: 2048,
  succeeded: 1,
  failed: 0,
  uncertain: 0,
};
const report = {
  asOf: '2026-12-02T17:40:30Z',
  sources: [],
  points: [first, last],
  total: { ...last, fromDate: first.fromDate, uncertain: 1 },
  ranking: [
    { id: '1', name: '模型甲', tokens: 2000 },
    { id: '2', name: '模型乙', tokens: 48 },
  ],
};
const path = '/overview?period=custom&fromDate=2026-12-01&toDate=2026-12-02';
const click = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));

/** 读回统计后逐行区分未知用量和零，追溯待核查时带上原概览的完整范围。 */
it('统计中断恢复，排行表与调用记录使用同一统计时点', async () => {
  vi.mocked(api).mockRejectedValueOnce(new ApiError(503001, '暂不可用')).mockResolvedValue(report);
  const { router } = renderRoutedPage(<ModelOverview />, path, []);
  await click('重新加载');
  await click('查看Token 消耗趋势数据');
  const usage = within(screen.getByRole('table', { name: 'Token 消耗趋势数据' }));
  expect(usage.getAllByText('—')).toHaveLength(2);
  expect(usage.getByText('2,048').closest('tr')).toHaveTextContent('0');
  await click('收起Token 消耗趋势数据');
  expect(screen.queryByRole('table', { name: 'Token 消耗趋势数据' })).toBeNull();
  await click('查看模型用量排行数据');
  const rank = within(screen.getByRole('table', { name: '模型用量排行数据' }));
  expect(rank.getByText('模型甲').closest('tr')).toHaveTextContent('2,000');
  expect(rank.getByText('模型乙').closest('tr')).toHaveTextContent('48');
  await click('查看调用结果趋势数据');
  const calls = within(screen.getByRole('table', { name: '调用结果趋势数据' }));
  expect(calls.queryByRole('button', { name: /失败/ })).toBeNull();
  fireEvent.click(calls.getByRole('button', { name: /待核查/ }));
  await waitFor(() => expect(router.state.location.pathname).toBe('/diagnostics'));
  expect(Object.fromEntries(new URLSearchParams(router.state.location.search))).toEqual({
    fromDate: first.fromDate,
    toDate: first.toDate,
    metric: 'uncertain',
    asOf: report.asOf,
    overviewPeriod: 'custom',
    overviewFromDate: first.fromDate,
    overviewToDate: last.toDate,
  });
});
it('无已记录用量时显示空排行，仍能核对结果趋势', async () => {
  vi.mocked(api).mockResolvedValue({ ...report, ranking: [] });
  renderRoutedPage(<ModelOverview />, path, []);
  await screen.findByText('所选期间暂无已记录的 Token 用量');
  expect(screen.getByRole('button', { name: '查看调用结果趋势数据' })).toBeEnabled();
});
