import { useState } from 'react';
import { App, ConfigProvider } from 'antd';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../shared/api';
import { controlAccessibility } from '../shared/controlAccessibility';
import { Application } from './Application';

// jsdom 缺少原生模态方法，组件测试仅替代开关，真正的焦点隔离由浏览器检查。
Object.defineProperties(HTMLDialogElement.prototype, {
  showModal: {
    configurable: true,
    value: function showModal(this: HTMLDialogElement) {
      this.open = true;
    },
  },
  close: {
    configurable: true,
    value: function close(this: HTMLDialogElement) {
      this.open = false;
    },
  },
});

// 路由测试使用画布不可用时的静态回退，鱼群操控由浏览器检查。
vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(null);

// jsdom 没有页面滚动，侧栏选中项的实际定位由浏览器验收。
Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', {
  configurable: true,
  value: vi.fn(),
});

/**
 * 仅控制身份服务是否暂不可用，安全边界和页面挂载使用真实应用组件。
 */
const service = vi.hoisted(() => ({ unavailable: false, logoutFailure: false }));

// CI 首次导入懒加载页面时，给入口挂载留下独立于后续交互断言的等待时间。
const pageLoad = { timeout: 4000 };

// 模拟已经认证且只有角色页查看权的会话，不执行任何外部写入。
vi.mock('../shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../shared/api')>()),
  api: vi.fn(async (path: string) => {
    // 注销失败不能先清空身份或静默吞掉界面反馈。
    if (path === '/auth/logout' && service.logoutFailure) throw new Error('退出暂不可用');
    // 返回后台前查看的来源已撤回，仅保留另一个可用来源。
    if (path === '/query/sources') return [{ id: '1', name: '订单' }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path === '/auth/me') {
      if (service.unavailable) throw new Error('服务连接暂不可用');
      return {
        userId: '1',
        username: 'test',
        displayName: '𠮷明',
        version: 1,
        mustChangePassword: false,
        permissionCodes: ['roles.view'],
      };
    }
    return { displayName: '𠮷明', primaryDepartment: null };
  }),
}));

// 草稿组件只用于观察应用是否卸载子树，不复制正式角色编辑业务。
vi.mock('../modules/iam/RolesPage', () => ({
  RolesPage: () => null,
  /**
   * 本地输入会在卸载后丢失，因此能直接暴露登录故障处理的回归。
   */
  RoleEditor: function Draft() {
    const [text, setText] = useState('');
    return (
      <input aria-label="角色草稿" value={text} onChange={(event) => setText(event.target.value)} />
    );
  },
}));

/**
 * 一级菜单与分组名称只包含可见中文，图标和展开箭头不参与命名。
 */
it('后台一级菜单逐项使用完整的中文名称', async () => {
  vi.mocked(api).mockResolvedValueOnce({
    userId: '1',
    displayName: '验收人员',
    permissionCodes: [
      'dashboard.view',
      'sources.view',
      'governance.view',
      'knowledge.view',
      'feedback.view',
      'roles.view',
      'models.view',
    ],
  });
  const router = createMemoryRouter([{ path: '*', element: <Application /> }], {
    initialEntries: ['/iam/roles'],
  });
  render(
    <ConfigProvider {...controlAccessibility} theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={new QueryClient()}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  const menu = await screen.findByRole('menu', { name: '后台管理菜单' });
  for (const name of [
    '总览',
    '数据源接入',
    '数据治理',
    '知识库与发布',
    '反馈处理',
    '人员与权限',
    '系统配置',
    '个人管理',
  ]) {
    // 精确匹配能发现 dashboard、right 等默认名称混入的情况。
    expect(screen.getByRole('menuitem', { name })).toBeVisible();
  }
  expect(menu.querySelectorAll('.anticon').length).toBeGreaterThan(0);
  expect(document.title).toBe('角色与功能权限 · DataOcean');
  // 详情页使用独立名称，返回时不把筛选词或对象编号带进标签标题。
  await act(() => router.navigate('/iam/roles/17/edit?keyword=内部角色'));
  expect(document.title).toBe('编辑角色 · DataOcean');
  await act(() => router.navigate(-1));
  expect(document.title).toBe('角色与功能权限 · DataOcean');
  expect(document.head.querySelectorAll('title')).toHaveLength(1);

  // 认证失效立即回到登录标题，不能在浏览器标签上残留原权限页面。
  await act(async () => {
    window.dispatchEvent(new Event('auth-expired'));
  });
  await waitFor(() => expect(document.title).toBe('登录 · DataOcean'));
});

/**
 * 按实际路由挂载应用，分别检查不存在的地址和真实权限限制。
 */
it('404 保留未知地址并可经问数首页进入有权访问的后台', async () => {
  service.unavailable = false;
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter([{ path: '*', element: <Application /> }], {
    initialEntries: ['/iam/users/unknown'],
  });
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  await screen.findByRole('heading', { name: '这条航线走丢了' });
  expect(document.title).toBe('页面不存在 · DataOcean');
  expect(router.state.location.pathname).toBe('/iam/users/unknown');
  expect(screen.queryByRole('menu', { name: '后台管理菜单' })).not.toBeInTheDocument();
  // 独立状态页不触发登录探测，进入有效地址后才读取身份。
  expect(api).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '返回首页' }));
  await waitFor(() => expect(router.state.location.pathname).toBe('/query'));
  expect(api).toHaveBeenCalledWith('/auth/me');
  expect(await screen.findByText('当前账号暂无问数权限。', undefined, pageLoad)).toBeVisible();
  expect(api).not.toHaveBeenCalledWith('/query/sources');
  // 同一账号从问数切换到后台时，两处头像都要保留完整的生僻姓氏。
  const queryMenu = await screen.findByRole('button', { name: /用户菜单/ });
  expect(within(queryMenu).getByText('𠮷')).toBeVisible();
  fireEvent.click(queryMenu);
  fireEvent.click(await screen.findByRole('menuitem', { name: '后台管理' }));
  await waitFor(() => expect(router.state.location.pathname).toBe('/iam/roles'));

  // 确实存在的页面仍按原功能权限限制访问。
  await act(() => router.navigate('/iam/users'));
  expect(await screen.findByText('当前无权查看此页面')).toBeInTheDocument();
  expect(document.title).toBe('无权访问 · DataOcean');
  // 统计权限缺失时直接给出看板拒绝态，不挂载图表或请求其数据。
  await act(() => router.navigate('/feedback-dashboard'));
  expect(await screen.findByRole('heading', { name: '当前无权查看此看板' })).toBeVisible();
  expect(vi.mocked(api).mock.calls.some(([path]) => path.startsWith('/feedback/overview'))).toBe(
    false,
  );

  // 从后台账号菜单返回问数，继续使用当前账号的问数权限。
  expect(screen.queryByRole('button', { name: '问数工作台' })).not.toBeInTheDocument();
  const adminMenu = screen.getByRole('button', { name: /用户菜单/ });
  expect(within(adminMenu).getByText('𠮷')).toBeVisible();
  fireEvent.click(adminMenu);
  const workbench = await screen.findByRole('menuitem', { name: '问数工作台' });
  await waitFor(() => {
    // 菜单浮层完成挂载后，三个入口同时可操作。
    expect(workbench).toBeVisible();
    expect(screen.getByRole('menuitem', { name: '账号信息' })).toBeVisible();
    expect(screen.getByRole('menuitem', { name: '退出登录' })).toBeVisible();
  });
  fireEvent.click(workbench);
  await waitFor(() => expect(router.state.location.pathname).toBe('/query'));
  expect(await screen.findByText('当前账号暂无问数权限。')).toBeVisible();
  expect(api).not.toHaveBeenCalledWith('/query/sources');
});

/**
 * 经过后台再返回时仅恢复本人问数定位，来源已撤回时继续执行工作台核权。
 */
it.each([false, true])('从后台菜单返回问数，切换账号为 %s', async (switchUser) => {
  const session = {
    userId: '1',
    displayName: '测试用户',
    permissionCodes: ['roles.view', 'query.view'],
  };
  vi.mocked(api).mockResolvedValueOnce(session);
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const position = '?source=2&request=17&conversation=9';
  const router = createMemoryRouter([{ path: '*', element: <Application /> }], {
    initialEntries: ['/query' + position + '&extra=ignored'],
  });
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );

  // 两次真实菜单点击之间模拟身份重新核验，不通过地址直接跳回工作台。
  const revoked = '当前数据源已不可访问，请选择其他数据源。';
  await screen.findByText(revoked, undefined, pageLoad);
  fireEvent.click(screen.getByRole('button', { name: /用户菜单/ }));
  fireEvent.click(await screen.findByRole('menuitem', { name: '后台管理' }));
  await screen.findByRole('menu', { name: '后台管理菜单' });
  if (switchUser) {
    // 新身份有同样的功能权限，也不能继承原用户的来源和轮次。
    await act(async () => {
      cache.setQueryData(['session'], { ...session, userId: '2', displayName: '其他用户' });
    });
    await screen.findByRole('button', { name: /其他用户.*用户菜单/ });
  }
  fireEvent.click(screen.getByRole('button', { name: /用户菜单/ }));
  fireEvent.click(await screen.findByRole('menuitem', { name: '问数工作台' }));
  await waitFor(() =>
    expect(router.state.location.search).toBe(switchUser ? '?source=1' : position),
  );
  if (!switchUser) expect(await screen.findByText(revoked)).toBeVisible();
  expect(vi.mocked(api).mock.calls.some(([path]) => path.startsWith('/query/requests'))).toBe(
    false,
  );
});

/** 登录完成后以问数为落点，权限只限制实际操作。 */
it('普通登录直接进入问数工作台', async () => {
  vi.mocked(api).mockImplementationOnce(async () => {
    throw new ApiError(401001, '请先登录');
  });
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter([{ path: '*', element: <Application /> }], {
    initialEntries: ['/login'],
  });
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  fireEvent.change(await screen.findByPlaceholderText('请输入登录名', undefined, pageLoad), {
    target: { value: 'test' },
  });
  expect(document.title).toBe('登录 · DataOcean');
  fireEvent.change(screen.getByPlaceholderText('请输入密码'), {
    target: { value: 'test-password' },
  });
  fireEvent.click(screen.getByRole('button', { name: /^登\s*录$/ }));
  await waitFor(() => expect(router.state.location.pathname).toBe('/query'));
  expect(await screen.findByRole('heading', { name: '问数工作台' })).toBeVisible();
  expect(document.title).toBe('问数工作台 · DataOcean');
  expect(api).not.toHaveBeenCalledWith('/query/sources');
});

/**
 * 暂时无法复核时遮挡旧展示并暂停操作，恢复连接后保留用户尚未提交的输入。
 */
describe('临时身份服务故障', () => {
  /**
   * 退出失败保留当前页面和会话展示，并向使用者明确说明可以重试。
   */
  it('退出失败时保留身份并提示原因', async () => {
    service.unavailable = false;
    service.logoutFailure = true;
    const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const router = createMemoryRouter([{ path: '*', element: <Application /> }], {
      initialEntries: ['/iam/roles'],
    });
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <App>
          <QueryClientProvider client={cache}>
            <RouterProvider router={router} />
          </QueryClientProvider>
        </App>
      </ConfigProvider>,
    );
    fireEvent.click(await screen.findByRole('button', { name: /用户菜单/ }));
    fireEvent.click(await screen.findByText('退出登录'));
    await screen.findByText('退出暂不可用');
    expect(cache.getQueryData(['session'])).not.toBeNull();
    expect(screen.queryByRole('heading', { name: '登录' })).not.toBeInTheDocument();
    service.logoutFailure = false;
  });

  /**
   * 只重新核验登录，不把连接重试变成业务重放或表单重建。
   */
  it('重新连接后保留原编辑草稿', async () => {
    service.unavailable = false;
    const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const router = createMemoryRouter([{ path: '*', element: <Application /> }], {
      initialEntries: ['/iam/roles/new'],
    });
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <App>
          <QueryClientProvider client={cache}>
            <RouterProvider router={router} />
          </QueryClientProvider>
        </App>
      </ConfigProvider>,
    );
    fireEvent.change(await screen.findByLabelText('角色草稿'), { target: { value: '未保存角色' } });
    expect(document.title).toBe('新增角色 · DataOcean');
    service.unavailable = true;
    await act(async () => {
      await cache.invalidateQueries({ queryKey: ['session'] });
    });
    await screen.findByText('暂时无法核验登录');
    expect(document.title).toBe('暂时无法核验登录 · DataOcean');
    expect(screen.getByLabelText('角色草稿')).toHaveValue('未保存角色');
    service.unavailable = false;
    fireEvent.click(screen.getByRole('button', { name: '重新连接' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(document.title).toBe('新增角色 · DataOcean');
    expect(screen.getByLabelText('角色草稿')).toHaveValue('未保存角色');
  });
});
