import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { ReactElement } from 'react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { SessionContext } from '../../../src/shared/session';
import { DashboardOverview } from '../../../src/modules/dashboard/DashboardOverview';
import { SourceOverview } from '../../../src/modules/datasource/SourceOverview';
import { FeedbackOverview } from '../../../src/modules/feedback-overview/FeedbackOverview';
import { GovernanceOverview } from '../../../src/modules/governance/GovernanceOverview';
import { KnowledgeOverview } from '../../../src/modules/knowledge/KnowledgeOverview';

vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));
// jsdom 核对状态、读数及恢复操作，实际图形和布局另由浏览器核对。
vi.mock('../../../src/modules/overview/OverviewChart', () => ({ OverviewChart: () => null }));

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
 * 完成日期输入框的真实焦点切换，由选择器处理失焦和键盘提交。
 */
function enterRange(from: string, to: string, keyboard = false) {
  const start = screen.getByLabelText('统计日期（开始）');
  const end = screen.getByLabelText('统计日期（结束）');
  act(() => start.focus());
  fireEvent.click(start);
  fireEvent.change(start, { target: { value: from } });
  if (keyboard) fireEvent.keyDown(start, { key: 'Tab' });
  act(() => end.focus());
  fireEvent.change(end, { target: { value: to } });
  if (keyboard) {
    // 保持结束日期焦点，单独验证回车提交。
    fireEvent.keyDown(end, { key: 'Enter' });
  } else {
    // 点击空白处时日期控件整体失焦。
    act(() => end.blur());
  }
}

/**
 * 倒置日期不得触发统计或悄悄交换边界；纠正为同一天仍可正常查询。
 */
it('总览拒绝倒置日期并恢复已应用范围，允许同日起止', async () => {
  vi.mocked(api).mockResolvedValue(emptyReport);
  const search = '?sourceId=42&period=custom&fromDate=2025-11-26&toDate=2025-12-15';
  const { router } = mount(<DashboardOverview />, '/dashboard' + search);
  await screen.findByText('暂无可统计的数据源');
  const reads = vi.mocked(api).mock.calls.length;

  // 原始输入倒置时，不改变已有图表、查询地址或两端日期。
  enterRange('2025-12-14', '2025-12-01');
  expect(await screen.findByText(/开始日期不能晚于结束日期/)).toBeVisible();
  expect(router.state.location.search).toBe(search);
  expect(vi.mocked(api).mock.calls).toHaveLength(reads);
  await waitFor(() => {
    // 日期组件在浮层收起后同步已应用的起止值。
    expect(screen.getByLabelText('统计日期（开始）')).toHaveValue('2025-11-26');
    expect(screen.getByLabelText('统计日期（结束）')).toHaveValue('2025-12-15');
  });

  // 同日统计必须是用户的明确选择。
  enterRange('2025-12-14', '2025-12-14');
  await waitFor(() =>
    expect(router.state.location.search).toBe(
      '?sourceId=42&period=custom&fromDate=2025-12-14&toDate=2025-12-14',
    ),
  );
  expect(screen.queryByText(/开始日期不能晚于结束日期/)).toBeNull();
  expect(vi.mocked(api).mock.calls.at(-1)?.[0]).toContain(
    'sourceId=42&fromDate=2025-12-14&toDate=2025-12-14',
  );
});

/**
 * 回车确认时输入框仍有焦点，也必须立即撤销倒置草稿并收起日历。
 */
it('统计日期回车拒绝倒置区间，无需再点击空白处', async () => {
  vi.mocked(api).mockResolvedValue(emptyReport);
  const search = '?period=custom&fromDate=2025-12-05&toDate=2025-12-10';
  const { router } = mount(<FeedbackOverview />, '/feedback-dashboard' + search);
  await screen.findByText('暂无可统计的数据源');
  const reads = vi.mocked(api).mock.calls.length;
  enterRange('2025-12-14', '2025-12-01', true);

  expect(await screen.findByText(/开始日期不能晚于结束日期/)).toBeVisible();
  // 不触发额外失焦，两个输入都应恢复为原区间。
  expect(screen.getByLabelText('统计日期（开始）')).toHaveValue('2025-12-05');
  expect(screen.getByLabelText('统计日期（结束）')).toHaveValue('2025-12-10');
  expect(vi.mocked(api).mock.calls).toHaveLength(reads);
  expect(router.state.location.search).toBe(search);
});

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

/**
 * 点开明细固定原截止时刻，权限撤销后关闭抽屉仍保留筛选。
 */
it('查看贡献记录后失权，隐藏旧记录并允许返回同一期间', async () => {
  const point = {
    fromDate: '2026-12-03',
    toDate: '2026-12-03',
    added: 1,
    resolved: 0,
    open: 1,
    awaitingVerification: null,
    otherClosed: 0,
    merged: 0,
    averageResolutionHours: null,
  };
  const report = {
    ...emptyReport,
    sources: [{ id: '7', name: '验收源' }],
    points: [point],
    total: point,
  };
  let denied = false;
  vi.mocked(api).mockImplementation(async (path) => {
    // 原统计仍可查看，明细在下一次核权时不可见。
    if (!path.startsWith('/feedback/overview/details?')) return report;
    if (denied) throw new ApiError(403003, '不可见');
    return {
      items: [{ issueId: '108', issueVersion: 3, sourceName: '验收源', occurredAt: report.asOf }],
      total: 1,
      pageNum: 1,
      pageSize: 10,
    };
  });
  const { router, client } = mount(
    <FeedbackOverview />,
    '/feedback-dashboard?sourceId=7&period=7',
    ['feedback.view'],
  );
  fireEvent.click(await screen.findByRole('button', { name: /查看新增问题明细/ }));
  const link = await screen.findByRole('link', { name: '#108' });
  expect(link).toHaveAttribute('href', '/feedback/108');
  const search = new URLSearchParams(router.state.location.search);
  expect(search.get('asOf')).toBe(report.asOf);
  expect(search.get('detailFromDate')).toBe(point.fromDate);
  expect(search.get('metric')).toBe('added');
  denied = true;
  await act(async () => {
    await client.invalidateQueries();
  });
  expect(await screen.findByText('当前无权查看这些记录')).toBeVisible();
  expect(screen.queryByText('#108')).not.toBeInTheDocument();
  fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape', keyCode: 27 });
  await waitFor(() => expect(router.state.location.search).toBe('?sourceId=7&period=7'));
});

/**
 * 聚合权限与业务列表权限分别核对，管理面板不可扩大个人明细的访问范围。
 */
it.each([true, false])('根据采集明细权限决定能否从总览下钻 %s', async (canDrill) => {
  const point = { fromDate: '2026-12-01', toDate: '2026-12-03', succeeded: 4, failed: 0 };
  vi.mocked(api).mockResolvedValue({
    ...emptyReport,
    sources: [{ id: '7', name: '验收源' }],
    points: [point],
    total: point,
    panels: ['collections'],
    authorizedSourceCount: 0,
  });
  const { router } = mount(
    <DashboardOverview />,
    '/dashboard?sourceId=7&period=7',
    canDrill ? ['sources-dashboard.view', 'collections.view'] : ['sources-dashboard.view'],
  );
  await screen.findByRole('heading', { name: '采集运行' });
  const button = screen.queryByRole('button', { name: /查看采集成功明细/ });
  if (!canDrill) {
    // 不能用统计读取资格获取记录链接。
    expect(button).toBeNull();
    expect(screen.queryByRole('link', { name: /采集记录/ })).toBeNull();
    return;
  }
  expect(screen.getByRole('link', { name: /采集记录/ })).toHaveAttribute(
    'href',
    '/collections?source=7',
  );
  fireEvent.click(button!);
  await waitFor(() => expect(router.state.location.pathname).toBe('/sources-dashboard'));
  const search = new URLSearchParams(router.state.location.search);
  expect(search.get('asOf')).toBe(emptyReport.asOf);
  expect(search.get('detailToDate')).toBe(point.toDate);
  expect(search.get('sourceId')).toBe('7');
  expect(search.get('metric')).toBe('succeeded');
});
