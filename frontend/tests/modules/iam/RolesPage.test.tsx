import { App, ConfigProvider } from 'antd';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { SessionContext } from '../../../src/shared/session';
import { renderPage } from '../../helpers/renderPage';
import { RolesPage } from '../../../src/modules/iam/RolesPage';

// 只替换角色请求，筛选、路由与表单继续使用正式组件。
vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  /**
   * 空列表不涉及外部写入，测试仅检查导航与可见查询条件的一致性。
   */
  api: vi.fn(async () => ({
    // 当前结果不含角色记录。
    items: [],
    // 当前有效页码。
    pageNum: 1,
    // 当前每页条数。
    pageSize: 10,
    // 当前条件下的总数。
    total: 0,
  })),
}));

/**
 * 清理详情场景的目录数据，避免干扰其他列表用例。
 */
afterEach(() => {
  vi.mocked(api).mockReset();
});

/**
 * 浏览器历史恢复已应用条件，翻页时保留用户尚未提交的查询输入。
 */
describe('角色列表查询上下文', () => {
  /**
   * 回退不能只恢复结果而留下空条件，页码变化也不能提交或抹掉新输入。
   */
  it('恢复历史筛选并保留翻页前未提交的输入', async () => {
    const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const router = createMemoryRouter([{ path: '*', element: <RolesPage /> }], {
      // 模拟先查询再重置后的两个浏览器历史位置。
      initialEntries: ['/iam/roles?name=界面', '/iam/roles'],
    });
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <App>
          <QueryClientProvider client={cache}>
            <SessionContext.Provider
              value={{
                // 只读验收身份不开放角色写入。
                userId: 'test-user',
                // 当前稳定登录名。
                username: 'test',
                // 当前展示姓名。
                displayName: '验收人员',
                // 当前人员修订。
                version: 1,
                // 已完成必要改密。
                mustChangePassword: false,
                // 仅授予角色列表查看能力。
                permissionCodes: ['roles.view'],
                // 当前显示安全修订。
                securityVersion: '1',
              }}
            >
              <RouterProvider router={router} />
            </SessionContext.Provider>
          </QueryClientProvider>
        </App>
      </ConfigProvider>,
    );
    const input = screen.getByRole('textbox', { name: '角色名称' });
    expect(input).toHaveValue('');
    await act(async () => {
      // 使用真实路由回退恢复上一轮筛选。
      await router.navigate(-1);
    });
    await waitFor(() => expect(input).toHaveValue('界面'));
    fireEvent.change(input, { target: { value: '尚未提交' } });
    await act(async () => {
      // 页码变化沿用原筛选，不提交当前草稿输入。
      await router.navigate('/iam/roles?name=界面&pageNum=2');
    });
    expect(input).toHaveValue('尚未提交');
  });
});

/**
 * 查看者可以核对部分授权和整页未授权的功能，不能直接改动授权。
 */
it('角色详情保留未授予的操作及页面，搜索后仍可区分受保护项', async () => {
  const role = {
    // 只授予入口权限。
    permissionCodes: ['query.view'],
    // 列表与详情指向同一个启用角色。
    id: '1',
    // 角色查看入口。
    name: '普通用户',
    // 角色当前状态。
    lifecycle: 'ENABLED',
    // 无人员分配。
    memberCount: 0,
  };
  /**
   * 分别返回角色事实和完整目录，成员页保留空列表。
   */
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/iam/roles/1') return role;
    if (path === '/iam/permissions') {
      // 首个页面部分授权，第二页无任何授权。
      return [
        {
          pageCode: 'query.view',
          name: '问数工作台',
          operations: [
            { code: 'query.view', name: '进入问数工作台' },
            { code: 'query.export', name: '导出结果' },
          ],
        },
        {
          pageCode: 'users.view',
          name: '人员管理',
          operations: [{ code: 'users.view', name: '查看人员', protected: true }],
        },
      ];
    }
    const items = path.startsWith('/iam/roles?') ? [role] : [];
    return { items, pageNum: 1, total: items.length, pageSize: 10 };
  });
  renderPage(<RolesPage />, '/iam/roles', ['roles.view']);
  fireEvent.click(await screen.findByText('普通用户'));
  expect((await screen.findByText('进入问数工作台')).closest('li')).toHaveTextContent('已授予');
  expect(screen.getByText('导出结果').closest('li')).toHaveTextContent('未授予');
  expect(screen.getByText('人员管理').closest('button')).toHaveTextContent('0 / 1');
  fireEvent.change(screen.getByLabelText('搜索页面或操作'), { target: { value: '查看人员' } });
  expect(screen.getByText('查看人员').closest('li')).toHaveTextContent(/未授予.*受保护/);
  expect(screen.queryByRole('checkbox')).toBeNull();
});

/**
 * 列表和详情可能处在不同修订，详情不可读时禁止借旧行恢复编辑操作。
 */
it.each([403003, 503001])('读取角色详情失败时隔离可写操作，状态码 %i', async (code) => {
  const role = {
    id: '8',
    name: '档案管理员',
    permissionCodes: [],
    memberCount: 0,
    lifecycle: 'ENABLED',
    version: 1,
  };
  const read = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(code, '无法加载'))
    .mockResolvedValue({ ...role, lifecycle: 'ARCHIVED', version: 3, description: '归档留存' });
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/iam/roles/8') return read();
    if (path === '/iam/permissions') return [];
    const items = path.startsWith('/iam/roles?') ? [role] : [];
    return { items, pageNum: 1, pageSize: 10, total: items.length };
  });
  renderPage(<RolesPage />, '/iam/roles', ['roles.view', 'roles.edit', 'roles.disable']);
  fireEvent.click(await screen.findByText(role.name));
  const detail = within(await screen.findByRole('dialog'));
  expect(detail.queryByRole('button', { name: '编辑角色' })).toBeNull();
  if (code === 403003) {
    // 当前没有详情权限时不显示可重试的操作。
    await detail.findByText('当前无权查看这些内容');
    expect(detail.queryByRole('button', { name: '重新加载' })).toBeNull();
    expect(read).toHaveBeenCalledOnce();
    return;
  }
  fireEvent.click(await detail.findByRole('button', { name: '重新加载' }));
  await waitFor(() => expect(detail.getByText('归档留存')).toBeVisible());
  expect(detail.queryByRole('button', { name: '编辑角色' })).toBeNull();
  expect(detail.queryByRole('button', { name: '停用' })).toBeNull();
  expect(read).toHaveBeenCalledTimes(2);
});
