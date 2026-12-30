import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { SourceOverview } from '../../../src/modules/datasource/SourceOverview';
// 图形绘制由图表组件的独立测试核对，此处保留真实统计请求、下钻与翻页。
vi.mock('../../../src/modules/overview/OverviewChart', () => ({ OverviewChart: () => null }));
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));
afterEach(() => {
  vi.mocked(api).mockReset();
});
const asOf = '2026-12-12T11:30:00Z';
const point = {
  sourceId: '7',
  fromDate: '2026-12-10',
  toDate: '2026-12-11',
  succeeded: 1,
  failed: 0,
  cancelled: 0,
  pending: 1,
  averageCollectionSeconds: 0,
};
const report = {
  sources: [{ id: '7', name: '归档库' }],
  asOf,
  grain: 'DAY',
  points: [point],
  total: point,
};
const url =
  '/sources-overview?period=custom&sourceId=7&fromDate=2026-12-10&toDate=2026-12-11&asOf=' +
  asOf +
  '&metric=';
/** 期间采集和日末结构存量不得共用记录编号的去向。 */
it.each([
  ['pending', 'PENDING', '/collections/changes?source=7&change=16'],
  ['averageCollectionSeconds', 'DURATION', '/collections?source=7&task=16'],
])('统计抽屉重试后按原截止时刻翻页，原记录链接正确 %s', async (metric, code, link) => {
  const records = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '暂不可用'))
    .mockResolvedValue({
      items: [
        {
          id: '16',
          kind: 'SUCCEEDED',
          sourceId: '7',
          sourceName: '归档库',
          taskNo: metric === 'pending' ? null : 'COL-016',
          durationSeconds: 0,
        },
      ],
      total: 21,
      pageSize: 10,
      pageNum: 1,
    });
  vi.mocked(api).mockImplementation(async (path) =>
    path.includes('/details?') ? records(path) : report,
  );
  renderRoutedPage(<SourceOverview />, url + metric, ['collections.view']);
  const drawer = within(await screen.findByRole('dialog'));
  fireEvent.click(await drawer.findByRole('button', { name: '重新加载' }));
  expect(await drawer.findByRole('link')).toHaveAttribute('href', link);
  expect(drawer.queryAllByText('耗时（秒）').length > 0).toBe(metric !== 'pending');
  fireEvent.click(drawer.getByText('2'));
  await waitFor(() => expect(records).toHaveBeenCalledTimes(3));
  const params = new URL(records.mock.calls.at(-1)![0], 'https://fixture.test').searchParams;
  expect(Object.fromEntries(params)).toMatchObject({
    metric: code,
    sourceId: '7',
    pageNum: '2',
    asOf,
    fromDate: point.fromDate,
    toDate: point.toDate,
  });
});
it('只有概览权时忽略深链接明细', async () => {
  vi.mocked(api).mockResolvedValue(report);
  renderRoutedPage(<SourceOverview />, url + 'failed', []);
  await screen.findByText('采集运行趋势');
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(vi.mocked(api).mock.calls.some(([path]) => path.includes('/details?'))).toBe(false);
});
