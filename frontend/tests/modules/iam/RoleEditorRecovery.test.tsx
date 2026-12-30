import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { App, ConfigProvider } from 'antd';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { SessionContext } from '../../../src/shared/session';
import { RoleEditor, RolesPage } from '../../../src/modules/iam/RolesPage';
// 只隔离网络边界，保留实际的表单、核对弹窗和失败恢复。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
const preview = { changes: [], affected: [], warnings: [], reviewToken: 'checked' };
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});
const role = {
  id: '8',
  name: '站点管理员',
  version: 4,
  lifecycle: 'ENABLED',
  memberCount: 2,
  permissionCodes: ['query.view', 'query.ask', 'query.protected'],
};
const catalog = [
  {
    pageCode: 'query.view',
    name: '问数工作台',
    operations: [
      { name: '打开工作台', code: 'query.view' },
      { name: '发起问数', code: 'query.ask', pagePermissionCode: 'query.view' },
      {
        name: '受保护操作',
        code: 'query.protected',
        pagePermissionCode: 'query.view',
        protected: true,
      },
    ],
  },
  {
    pageCode: 'sources.view',
    name: '数据源接入',
    operations: [
      { name: '查看连接', code: 'sources.view' },
      { name: '启用连接', code: 'sources.enable', pagePermissionCode: 'sources.view' },
    ],
  },
];

/**
 * 返回地址与原角色版本必须经过实际路由和查询缓存。
 */
function openEditor(mode: 'copy' | 'edit' | 'view') {
  const router = createMemoryRouter(
    [
      { path: '/iam/roles', element: <div>回到角色列表</div> },
      { path: '/iam/roles/new', element: <RoleEditor /> },
      { path: '/iam/roles/:id', element: <RoleEditor /> },
    ],
    {
      initialEntries: [
        {
          pathname: mode === 'copy' ? '/iam/roles/new' : '/iam/roles/8',
          search: mode === 'view' ? '?mode=view' : '',
          state: {
            copy: mode === 'copy' ? role : null,
            returnSearch: 'name=station&pageNum=3&pageSize=20',
          },
        },
      ],
    },
  );
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <ConfigProvider theme={{ token: { motion: false } }} button={{ autoInsertSpace: false }}>
      <App>
        <QueryClientProvider client={client}>
          <SessionContext.Provider
            value={{
              userId: '7',
              username: 'tester',
              displayName: '经办人员',
              version: 1,
              mustChangePassword: false,
              securityVersion: '1',
              permissionCodes: ['roles.view', 'roles.edit', 'roles.create'],
            }}
          >
            <RouterProvider router={router} />
          </SessionContext.Provider>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return { router, client };
}

it('复制时剔除受保护能力，依赖随页面勾选，核对失败仍保留草稿及新建返回分页', async () => {
  let failed = true;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/iam/permissions') return catalog;
    if (failed) throw new ApiError(503001, '核对暂不可用');
    return preview;
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '9' });
  const { router } = openEditor('copy');
  expect(await screen.findByDisplayValue('站点管理员（副本）')).toBeVisible();
  const protectedItem = screen.getByRole('checkbox', { name: '受保护操作' });
  expect(protectedItem).toBeDisabled();
  expect(protectedItem).not.toBeChecked();
  fireEvent.click(screen.getByRole('checkbox', { name: '打开工作台' }));
  expect(screen.getByRole('checkbox', { name: '发起问数' })).not.toBeChecked();
  fireEvent.click(screen.getByRole('checkbox', { name: '发起问数' }));
  expect(screen.getByRole('checkbox', { name: '打开工作台' })).toBeChecked();
  fireEvent.click(screen.getByRole('button', { name: /数据源接入/ }));
  fireEvent.click(screen.getByRole('checkbox', { name: '启用连接' }));
  expect(screen.getByRole('checkbox', { name: '查看连接' })).toBeChecked();
  const review = screen.getByRole('button', { name: '核对变更' });
  fireEvent.click(review);
  await screen.findByRole('alert');
  expect(mutation).not.toHaveBeenCalled();
  failed = false;
  fireEvent.click(review);
  fireEvent.click(await screen.findByRole('button', { name: '确认保存' }));
  await screen.findByText('回到角色列表');
  const saved = vi.mocked(mutation).mock.calls[0];
  expect(saved[0]).toBe('/iam/roles');
  expect(saved[2]).toMatchObject({
    permissionCodes: ['query.ask', 'query.view', 'sources.enable', 'sources.view'],
    reviewToken: 'checked',
  });
  expect(router.state.location.search).toBe('?pageNum=1&pageSize=20');
});

it('普通编辑不得间接移除受保护能力，提交保持原修订和列表筛选', async () => {
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/iam/permissions' ? catalog : path === '/iam/roles/8' ? role : preview,
  );
  vi.mocked(mutation).mockResolvedValue({ targetId: '8' });
  const { router } = openEditor('edit');
  const name = await screen.findByDisplayValue(role.name);
  expect(screen.getByRole('checkbox', { name: '打开工作台' })).toBeDisabled();
  expect(screen.getByRole('button', { name: '核对变更' })).toBeDisabled();
  fireEvent.change(name, { target: { value: '站点负责人' } });
  fireEvent.click(screen.getByRole('button', { name: '核对变更' }));
  fireEvent.click(await screen.findByRole('button', { name: '返回修改' }));
  expect(name).toHaveValue('站点负责人');
  fireEvent.click(screen.getByRole('button', { name: '核对变更' }));
  fireEvent.click(await screen.findByRole('button', { name: '确认保存' }));
  await screen.findByText('回到角色列表');
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    name: '站点负责人',
    expectedVersion: 4,
    permissionCodes: role.permissionCodes,
  });
  expect(router.state.location.search).toBe('?name=station&pageNum=3&pageSize=20');
});

it.each([
  ['disable', '停用角色', '停用原因', 'ENABLED'],
  ['enable', '启用角色', '启用原因', 'DISABLED'],
  ['archive', '归档角色', '归档原因', 'DISABLED'],
])('角色状态变更核对最新目标并在失败后恢复 %s', async (action, title, label, lifecycle) => {
  const item = { ...role, lifecycle };
  let failed = true;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.endsWith('/impact-preview')) {
      if (failed) throw new ApiError(409001, '关联发生变化');
      return preview;
    }
    return { items: [item], total: 1, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '8' });
  renderPage(<RolesPage />, '/iam/roles', ['roles.view', 'roles.' + action]);
  fireEvent.click(await screen.findByRole('button', { name: title }));
  const dialog = within(await screen.findByRole('dialog'));
  const reason = await dialog.findByLabelText(label);
  fireEvent.change(reason, { target: { value: '岗位调整' } });
  fireEvent.click(dialog.getByRole('button', { name: '核对影响' }));
  await dialog.findByRole('alert');
  expect(mutation).not.toHaveBeenCalled();
  expect(reason).toHaveValue('岗位调整');
  failed = false;
  fireEvent.click(dialog.getByRole('button', { name: '核对影响' }));
  fireEvent.click(await screen.findByRole('button', { name: '确认' + title }));
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0]).toMatchObject([
    '/iam/roles/8/' + action,
    'POST',
    { reason: '岗位调整', expectedVersion: 4, reviewToken: 'checked' },
    'roles.' + action,
    expect.any(String),
  ]);
});

it('编辑中后台回读新修订，旧表单不能冒用新版本覆盖别人的维护', async () => {
  let revision = 4;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/iam/permissions') return catalog;
    if (path === '/iam/roles/8') return { ...role, version: revision };
    throw new ApiError(409001, '角色已变化');
  });
  const { client } = openEditor('edit');
  const name = await screen.findByDisplayValue(role.name);
  fireEvent.change(name, { target: { value: '我正在编辑的角色' } });
  revision = 5;
  await act(async () => {
    await client.invalidateQueries({ queryKey: ['role', '8'] });
  });
  expect(client.getQueryData(['role', '8'])).toMatchObject({ version: 5 });
  fireEvent.click(screen.getByRole('button', { name: '核对变更' }));
  await screen.findByRole('alert');
  const body = vi
    .mocked(api)
    .mock.calls.find(([path]) => path.endsWith('/impact-preview'))?.[1]?.body;
  expect(body).toMatchObject({ expectedVersion: 4, proposal: { name: '我正在编辑的角色' } });
  expect(name).toHaveValue('我正在编辑的角色');
  expect(mutation).not.toHaveBeenCalled();
});

it('回看模式只读并可以原路返回，无需处理离开确认', async () => {
  vi.mocked(api).mockImplementation(async (path) => (path === '/iam/permissions' ? catalog : role));
  const { router } = openEditor('view');
  expect(await screen.findByDisplayValue(role.name)).toBeDisabled();
  expect(screen.queryByRole('button', { name: '核对变更' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '取消' }));
  await screen.findByText('回到角色列表');
  expect(router.state.location.search).toBe('?name=station&pageNum=3&pageSize=20');
});

/** 暂时不可用的授予目录不能以空集覆盖原授权。 */
it('授予上限读取失败重试后，依据上限版本核对而非列表版本', async () => {
  const grant = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '暂时不可用'))
    .mockResolvedValue({ version: 11, grantablePermissionCodes: ['query.view'] });
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.endsWith('/grant-limit')) return grant();
    if (path === '/iam/permissions') return catalog;
    if (path.endsWith('/impact-preview')) return preview;
    return { items: [role], total: 1, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '8' });
  renderPage(<RolesPage />, '/iam/roles', ['roles.view', 'roles.protected']);
  fireEvent.click(await screen.findByRole('button', { name: '更多' }));
  fireEvent.click(await screen.findByText('调整授予上限'));
  const modal = within(await screen.findByRole('dialog'));
  const retry = await modal.findByRole('button', { name: '重新加载' });
  expect(modal.getByRole('button', { name: '核对影响' })).toBeDisabled();
  fireEvent.click(retry);
  const reason = await modal.findByLabelText('变更原因');
  fireEvent.change(reason, { target: { value: '核定权限上限' } });
  fireEvent.click(modal.getByRole('button', { name: '核对影响' }));
  fireEvent.click(await screen.findByRole('button', { name: '确认调整授予上限' }));
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 3)).toEqual([
    '/iam/roles/8/grant-limit',
    'PUT',
    {
      expectedVersion: 11,
      grantablePermissionCodes: ['query.view'],
      reason: '核定权限上限',
      reviewToken: 'checked',
    },
  ]);
});

/** 初始加载恢复后，离开未保存表单需要显式确认。 */
it('角色详情失败重读后保留继续编辑选择，放弃时返回原位置', async () => {
  const read = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '暂不可用'))
    .mockResolvedValue(role);
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/iam/permissions' ? catalog : read(),
  );
  openEditor('edit');
  fireEvent.click(await screen.findByRole('button', { name: '重新加载' }));
  fireEvent.change(await screen.findByDisplayValue(role.name), { target: { value: '尚未保存' } });
  const leaving = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(leaving);
  expect(leaving.defaultPrevented).toBe(true);
  const cancel = screen.getByRole('button', { name: '取消' });
  fireEvent.click(cancel);
  fireEvent.click(await screen.findByRole('button', { name: '继续编辑' }));
  expect(screen.getByDisplayValue('尚未保存')).toBeInTheDocument();
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  fireEvent.click(cancel);
  fireEvent.click(await screen.findByRole('button', { name: '放弃修改并离开' }));
  await screen.findByText('回到角色列表');
  expect(mutation).not.toHaveBeenCalled();
});
