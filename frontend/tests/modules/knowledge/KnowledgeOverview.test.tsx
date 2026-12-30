import { fireEvent, screen, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { KnowledgeOverview } from '../../../src/modules/knowledge/KnowledgeOverview';
// 真实下钻和数据表仅隔离绘图和网络。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));
vi.mock('../../../src/modules/overview/OverviewChart', () => ({ OverviewChart: () => null }));
afterEach(() => {
  vi.mocked(api).mockReset();
});
const point = {
  fromDate: '2026-12-01',
  toDate: '2026-12-02',
  available: 3,
  updating: 2,
  paused: 1,
  forbidden: 1,
  errors: 1,
  published: 1,
  failed: 1,
};
const report = {
  total: point,
  points: [point],
  grain: 'DAY',
  sources: [],
  asOf: '2026-12-02T11:00:00Z',
};
it.each([
  ['available', 'knowledge.view', '/knowledge/13?source=7&revisionId=90'],
  ['errors', 'releases.view', '/releases/15?source=7&runId=run-2'],
])('按 %s 追溯旧版文档或异常运行，不能跳转到当前最新版本', async (metric, right, href) => {
  const row = {
    id: '4',
    sourceId: '7',
    sourceName: '样本库',
    kind: 'FAILED',
    title: '回看目标',
    ...(metric === 'available'
      ? { documentId: '13', revisionId: '90' }
      : { taskId: '15', runId: 'run-2' }),
  };
  const read = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '暂不可用'))
    .mockResolvedValue({ items: [row], pageNum: 1, pageSize: 10, total: 1 });
  vi.mocked(api).mockImplementation(async (url) => (url.includes('/details?') ? read() : report));
  renderRoutedPage(<KnowledgeOverview />, '/overview?metric=' + metric, [right]);
  const modal = within(await screen.findByRole('dialog'));
  fireEvent.click(await modal.findByRole('button', { name: '重新加载' }));
  expect(await modal.findByRole('link', { name: '回看目标' })).toHaveAttribute('href', href);
});
