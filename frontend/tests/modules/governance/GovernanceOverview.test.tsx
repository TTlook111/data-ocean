import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { GovernanceOverview } from '../../../src/modules/governance/GovernanceOverview';
// 从真实统计抽屉返回对象及候选，图形绘制另由概览组件核对。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));
vi.mock('../../../src/modules/overview/OverviewChart', () => ({ OverviewChart: () => null }));
afterEach(() => {
  vi.mocked(api).mockReset();
});
const point = {
  sourceId: '7',
  fromDate: '2026-12-10',
  toDate: '2026-12-11',
  tableConfirmed: 1,
  fieldConfirmed: 2,
  relationConfirmed: 1,
  metricConfirmed: 1,
  pendingReview: 2,
  complete: 1,
  inProgress: 1,
  unstarted: 0,
};
const report = {
  sources: [{ id: '7', name: '样本源' }],
  asOf: '2026-12-12T11:30:00Z',
  grain: 'DAY',
  points: [point],
  total: point,
};
const path =
  '/overview?sourceId=7&metric=pendingReview&detailPage=2&detailFromDate=2026-12-10&detailToDate=2026-12-11&asOf=' +
  report.asOf;
it('待复核明细按对象类型定位候选或字段，回看时保留原页和截止时点', async () => {
  const rows = ['TABLE', 'COLUMN', 'RELATION', 'METRIC'].map((kind, i) => ({
    id: String(i),
    kind,
    targetId: String(i + 12),
    objectId: '61',
    sourceId: '7',
    sourceName: '样本源',
    label: '条目' + i,
  }));
  const read = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '超时'))
    .mockResolvedValue({ items: rows, pageNum: 2, pageSize: 10, total: 14 });
  vi.mocked(api).mockImplementation(async (url) =>
    url.includes('/details?') ? read(url) : report,
  );
  const { router } = renderRoutedPage(<GovernanceOverview />, path, ['governance.view']);
  const drawer = within(await screen.findByRole('dialog'));
  fireEvent.click(await drawer.findByRole('button', { name: '重新加载' }));
  const links = await drawer.findAllByRole('link');
  expect(links.map((link) => link.getAttribute('href'))).toEqual(
    ['table', 'columns&entry=13', 'relations&candidate=14', 'metrics&candidate=15'].map(
      (suffix) => '/governance/61?source=7&section=' + suffix,
    ),
  );
  expect(read.mock.calls[1][0]).toContain('metric=RECHECK');
  fireEvent.click(links[2]);
  await waitFor(() => expect(router.state.location.pathname).toBe('/governance/61'));
  expect(router.state.location.state.governanceOverviewSearch).toContain('detailPage=2');
});
it('原统计时点的对象不可访问时，不能进入无范围的治理工作台', async () => {
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.includes('/details?')) throw new ApiError(404001, '不可读取');
    return report;
  });
  renderRoutedPage(<GovernanceOverview />, path, ['governance.view']);
  const dialog = within(await screen.findByRole('dialog'));
  await dialog.findByText('当前无权查看这些记录');
  expect(dialog.queryByRole('link')).toBeNull();
});
