import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { ReactElement } from 'react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, ApiError } from '../../shared/api';
import { SessionContext } from '../../shared/session';
import { DashboardOverview } from '../dashboard/DashboardOverview';
import { SourceOverview } from '../datasource/SourceOverview';
import { FeedbackOverview } from '../feedback-overview/FeedbackOverview';
import { GovernanceOverview } from '../governance/GovernanceOverview';
import { KnowledgeOverview } from '../knowledge/KnowledgeOverview';

vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
  api: vi.fn(),
}));
// jsdom 核对状态、读数及恢复操作，实际图形和布局另由浏览器核对。
vi.mock('./OverviewChart', () => ({ OverviewChart: () => null }));

/** 空范围与有范围内的零值使用不同的正式接口形状。 */
const emptyReport = {
  sources: [],
  asOf: '2026-12-03T01:00:00Z',
  grain: 'DAY',
  points: [],
  total: null,
};

/**
 * 各用例使用独立的登录权限、地址与查询缓存，按钮经真实路由跳转。
 */
function mount(page: ReactElement, url = '/feedback-dashboard', rights: string[] = []) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter(
    [
      { path: '/datasources', element: '数据源管理' },
      { path: '*', element: page },
    ],
    { initialEntries: [url] },
  );
  render(
    <QueryClientProvider client={client}>
      <SessionContext.Provider
        value={{
          userId: '1',
          username: 'viewer',
          displayName: '验收人',
          version: 1,
          securityVersion: '1',
          mustChangePassword: false,
          permissionCodes: rights,
        }}
      >
        <RouterProvider router={router} />
      </SessionContext.Provider>
    </QueryClientProvider>,
  );
  return { client, router };
}

/**
 * 五个看板的空范围与数据源管理使用同一种简洁空态，普通用户不查询管理列表。
 */
it.each([
  ['总览', <DashboardOverview />],
  ['接入', <SourceOverview />],
  ['治理', <GovernanceOverview />],
  ['知识', <KnowledgeOverview />],
  ['反馈', <FeedbackOverview />],
] as const)('%s概览正确区分空范围与权限拒绝', async (_label, page) => {
  vi.mocked(api).mockResolvedValue(emptyReport);
  mount(page);
  const description = await screen.findByText('暂无可统计的数据源');
  expect(description.closest('.ant-empty')).toHaveClass('ant-empty-normal');
  expect(screen.queryByRole('heading', { name: '暂无可统计的数据源' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '前往数据源管理' })).not.toBeInTheDocument();
  expect(vi.mocked(api).mock.calls.some(([url]) => url === '/datasources?pageSize=1')).toBe(false);
});

/**
 * 个人范围为空并不证明全站未接入，管理入口同时依赖功能权限和全站总数。
 */
it.each([0, 3])('核对管理列表总数 %i 后决定是否提供接入入口', async (total) => {
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/datasources?pageSize=1' ? { total } : emptyReport,
  );
  const { client, router } = mount(<FeedbackOverview />, '/feedback-dashboard', [
    'sources.view',
    'sources.create',
  ]);
  await waitFor(() =>
    expect(client.getQueryState(['datasources', 'pageSize=1'])?.status).toBe('success'),
  );
  if (total === 0) {
    // 只有首次接入时跳到已有管理页。
    fireEvent.click(await screen.findByRole('button', { name: '前往数据源管理' }));
    await waitFor(() => expect(router.state.location.pathname).toBe('/datasources'));
  } else {
    expect(screen.queryByRole('button', { name: '前往数据源管理' })).not.toBeInTheDocument();
  }
});

/**
 * 服务端明确拒绝统计时只显示锁形提示，未确定来源是否存在的 404 可以清除来源后重读。
 */
it('所选来源不可用时保留日期，返回全部可见范围后按服务端结果核权', async () => {
  vi.mocked(api)
    .mockRejectedValueOnce(new ApiError(404001, '不可见'))
    .mockRejectedValue(new ApiError(403003, '权限不足'));
  const { router } = mount(
    <FeedbackOverview />,
    '/feedback-dashboard?sourceId=42&period=custom&fromDate=2026-11-26&toDate=2026-12-02',
  );
  await screen.findByRole('heading', { name: '所选数据源不可用' });
  expect(screen.queryByText('当前无权查看此看板')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '查看全部可见数据源' }));
  await screen.findByRole('heading', { name: '当前无权查看此看板' });
  expect(screen.getByRole('button', { name: '返回账号信息' })).toBeVisible();
  expect(screen.queryByRole('button', { name: '重新读取' })).not.toBeInTheDocument();
  const range = new URLSearchParams(router.state.location.search);
  expect(range.get('sourceId')).toBeNull();
  expect(range.get('fromDate')).toBe('2026-11-26');
  expect(range.get('toDate')).toBe('2026-12-02');
});

/**
 * 统计读取失败后重试同一范围，数值为零的有效统计继续展示原图和原读数。
 */
it('重试成功后正常展示反馈零值', async () => {
  const zero = {
    fromDate: '2026-12-03',
    toDate: '2026-12-03',
    added: 0,
    resolved: 0,
    open: 0,
    awaitingVerification: 0,
    otherClosed: 0,
    merged: 0,
    averageResolutionHours: null,
  };
  vi.mocked(api)
    .mockRejectedValueOnce(new ApiError(503001, '服务暂时不可用'))
    .mockResolvedValue({
      ...emptyReport,
      sources: [{ id: '7', name: '验收源' }],
      points: [zero],
      total: zero,
    });
  mount(<FeedbackOverview />);
  const failure = await screen.findByRole('alert');
  expect(within(failure).getByRole('heading', { name: '暂时无法读取统计' })).toBeVisible();
  fireEvent.click(within(failure).getByRole('button', { name: '重新读取' }));
  const title = await screen.findByRole('heading', { name: '新增与解决趋势' });
  const panel = title.closest('section')!;
  expect(within(panel).getAllByText('0').length).toBeGreaterThanOrEqual(2);
  expect(screen.queryByText('暂无可统计的数据源')).not.toBeInTheDocument();
  expect(vi.mocked(api).mock.calls[0][0]).toBe(vi.mocked(api).mock.calls[1][0]);
});
