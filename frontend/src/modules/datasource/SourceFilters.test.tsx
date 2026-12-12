import { fireEvent, screen, waitFor } from '@testing-library/react';
import { useLocation, useNavigate } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api } from '../../shared/api';
import { renderPage } from '../../shared/test/renderPage';
import { CatalogPage } from './CatalogPage';
import { CollectionPage } from './CollectionPage';
import { StructureChanges } from './StructureChangePage';

/**
 * 保留正式 URL 编码和导航，只替换数据请求。
 */
vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
  api: vi.fn(),
}));

/**
 * 对三个页面提供相同来源及空列表，保留目录专用的分页结构。
 */
beforeEach(() => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/datasources/options')) {
      // 同一数据源内切换历史，避免依赖组件切源重建。
      return [{ id: '1', name: '测试源', type: 'MYSQL', version: 1, lifecycle: 'ENABLED' }];
    }
    const page = { items: [], total: 0, pageNum: 1, pageSize: 10 };
    return path.includes('/catalog?') ? { page, currentSnapshotId: '2' } : page;
  });
});

/**
 * 通过同一内存路由模拟浏览器历史与只改变页码的导航。
 */
function HistoryControls() {
  const navigate = useNavigate();
  const { search } = useLocation();
  return (
    <>
      {/* 保留页面实例，核对已应用条件与尚未提交的草稿。 */}
      <button onClick={() => navigate(-1)}>后退</button>
      <button onClick={() => navigate(1)}>前进</button>
      <button onClick={() => navigate(search + '&pageNum=2')}>切页</button>
      <output aria-label="当前查询">{decodeURIComponent(search)}</output>
    </>
  );
}

/**
 * 每个来源页面在切页时保留输入，后退与前进到不同条件时使用对应历史。
 */
it.each([
  ['变化对象', 'keyword', <StructureChanges source="1" />],
  ['采集编号', 'taskNoKeyword', <CollectionPage />],
  ['对象名或解释', 'objectKeyword', <CatalogPage />],
] as const)('%s 跟随查询历史且切页不丢草稿', async (label, key, page) => {
  renderPage(
    <>
      <HistoryControls />
      {page}
    </>,
    '/?source=1&' + key + '=库存',
    ['collections.view', 'catalog.view'],
  );
  const input = await screen.findByLabelText(label);
  await waitFor(() => expect(input).toHaveValue('库存'));
  fireEvent.change(input, { target: { value: '商品' } });
  fireEvent.click(screen.getByText('查询'));
  await screen.findByText(new RegExp(key + '=商品'));
  fireEvent.click(screen.getByText('后退'));
  await waitFor(() => expect(input).toHaveValue('库存'));
  fireEvent.click(screen.getByText('前进'));
  await waitFor(() => expect(input).toHaveValue('商品'));
  fireEvent.change(input, { target: { value: '未提交' } });
  fireEvent.click(screen.getByText('切页'));
  await screen.findByText(/pageNum=2/);
  expect(input).toHaveValue('未提交');
});

/**
 * 范围清除与重置含义不同，历史还原后重新提交必须带上枚举与折叠日期。
 */
it.each(['taskId', 'objectId'])('查看全部会清除 %s，重置保留入口', async (scope) => {
  const query =
    'source=1&' +
    scope +
    '=7&keyword=库存&changeType=OBJECT_ADDED&stage=COMPLETED&fromDate=2026-11-01&toDate=2026-11-03';
  renderPage(
    <>
      <HistoryControls />
      <StructureChanges source="1" />
    </>,
    '/?' + query,
    ['collections.view'],
  );
  const input = screen.getByLabelText('变化对象');
  fireEvent.click(screen.getByText('查看全部变化'));
  await waitFor(() => expect(input).toHaveValue(''));
  fireEvent.click(screen.getByText('查询'));
  await screen.findByText(/pageNum=1/);
  expect(screen.getByLabelText('当前查询').textContent).not.toMatch(
    /keyword|changeType|stage|Date|taskId|objectId/,
  );
  fireEvent.click(screen.getByText('后退'));
  fireEvent.click(screen.getByText('后退'));
  await waitFor(() => expect(input).toHaveValue('库存'));
  expect(screen.getByText('新增对象')).toBeVisible();
  expect(screen.getByText('已完成')).toBeVisible();
  fireEvent.click(screen.getByText('查询'));
  await waitFor(() =>
    expect(
      vi
        .mocked(api)
        .mock.calls.some(([path]) => decodeURIComponent(path).includes(query + '&pageNum=1')),
    ).toBe(true),
  );
  fireEvent.click(screen.getByText('重置'));
  expect(screen.getByLabelText('当前查询').textContent).toContain(scope + '=7');
  expect(input).toHaveValue('');
});
