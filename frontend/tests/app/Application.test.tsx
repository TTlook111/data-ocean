import { useState } from 'react';
import { App, ConfigProvider } from 'antd';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../../src/shared/api';
import { controlAccessibility } from '../../src/shared/controlAccessibility';
import { Application } from '../../src/app/Application';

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
vi.mock('../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../src/shared/api')>()),
  api: vi.fn(async (path: string) => {
    // 注销失败不能先清空身份或静默吞掉界面反馈。
    if (path === '/auth/logout' && service.logoutFailure) throw new Error('退出暂不可用');
    // 返回后台前查看的来源已撤回，仅保留另一个可用来源。
    if (path === '/query/sources') return [{ id: '1', name: '订单' }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path === '/query/requests/17') {
      // 可读历史独立返回原轮内容，用于区分重新读取与重复发送。
      return {
        id: '17',
        sourceId: '1',
        conversationId: '9',
        question: '上周订单数量',
        state: 'WAIT_EXPIRED',
        executionState: 'NOT_SUBMITTED',
      };
    }
    if (path === '/query/conversations/9/requests') return [{ id: '17' }];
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
    // 只提供页面外壳所需的身份和名片，业务读取失败不能破坏导航。
    if (path.startsWith('/auth/')) return null;
    if (path === '/account') {
      // 个人管理入口使用同一份账号资料渲染名片及顶栏。
      return {
        id: '1',
        displayName: '𠮷明',
        username: 'test',
        displayStatus: 'ENABLED',
        primaryDepartment: null,
        secondaryDepartments: [],
        roles: [],
      };
    }
    throw new Error('业务服务暂不可用');
  }),
}));

// 草稿组件只用于观察应用是否卸载子树，不复制正式角色编辑业务。
vi.mock('../../src/modules/iam/RolesPage', () => ({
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
 * 使用正式控件配置和路由隔离各场景的缓存，关闭动画避免浮层残留。
 */
function mountApplication(path: string) {
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter([{ path: '*', element: <Application /> }], {
    initialEntries: [path],
  });
  render(
    <ConfigProvider {...controlAccessibility} theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return { cache, router };
}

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
  const { router } = mountApplication('/iam/roles');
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
  const { router } = mountApplication('/iam/users/unknown');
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
  const position = '?source=2&request=17&conversation=9';
  const { cache, router } = mountApplication('/query' + position + '&extra=ignored');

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

/**
 * 工作台与个人后台往返时首先核验访问，再读取原问题，主动新建后不能回到旧轮次。
 */
it('从本人后台恢复原问题，新建后只保留来源', async () => {
  vi.mocked(api).mockResolvedValueOnce({
    userId: '1',
    displayName: '问数用户',
    permissionCodes: ['query.view', 'query.ask'],
  });
  const position = '?source=1&request=17&conversation=9';
  const { router } = mountApplication('/query' + position);

  /**
   * 没有管理权限的提问人仍可以经账号信息返回原工作台。
   */
  async function visitAccount() {
    fireEvent.click(screen.getByRole('button', { name: /用户菜单/ }));
    fireEvent.click(await screen.findByRole('menuitem', { name: '后台管理' }));
    await screen.findByRole('region', { name: '基本信息' }, pageLoad);
    fireEvent.click(screen.getByRole('button', { name: /用户菜单/ }));
    fireEvent.click(await screen.findByRole('menuitem', { name: '问数工作台' }));
  }
  await screen.findByRole('region', { name: '当前轮次' }, pageLoad);
  await visitAccount();
  expect(await screen.findByRole('region', { name: '当前轮次' })).toHaveTextContent('上周订单数量');
  expect(router.state.location.search).toBe(position);
  fireEvent.click(screen.getByRole('button', { name: '新建问数' }));
  await screen.findByText('想查什么数据？');
  await visitAccount();
  expect(await screen.findByText('想查什么数据？')).toBeVisible();
  expect(router.state.location.search).toBe('?source=1');
  expect(vi.mocked(api).mock.calls.filter(([path]) => path === '/query/requests/17')).toHaveLength(
    2,
  );
  expect(vi.mocked(api).mock.calls.some(([, options]) => options?.method === 'POST')).toBe(false);
});

/**
 * 首次核验失败不得渲染问数，恢复后强制改密仍优先于历史地址。
 */
it('首次核验失败重连后要求改密，放弃时注销并退回登录页', async () => {
  vi.mocked(api).mockRejectedValueOnce(new Error('暂时无法连接'));
  const { router } = mountApplication('/query?source=1&request=17');
  const retry = await screen.findByRole('button', { name: '重新连接' });
  vi.mocked(api).mockResolvedValueOnce({
    userId: '1',
    displayName: '首次登录用户',
    mustChangePassword: true,
    permissionCodes: ['query.view'],
  });
  fireEvent.click(retry);
  expect(await screen.findByRole('heading', { name: '设置新密码' }, pageLoad)).toBeVisible();
  expect(api).not.toHaveBeenCalledWith('/query/sources');
  // 注销成功后，身份接口应明确返回未登录，不再恢复退出前的地址。
  vi.mocked(api)
    .mockResolvedValueOnce(null)
    .mockRejectedValueOnce(new ApiError(401001, '请先登录'));
  fireEvent.click(screen.getByRole('button', { name: '返回登录' }));
  await waitFor(() => expect(router.state.location.pathname).toBe('/login'));
  expect(router.state.location.search).toBe('');
});

/**
 * 不同详情返回时不能混用上一个页面的搜索参数。
 */
it('从反馈详情及角色编辑的面包屑回到各自列表', async () => {
  vi.mocked(api).mockResolvedValueOnce({
    userId: '1',
    displayName: '管理员',
    permissionCodes: ['feedback.view', 'roles.view'],
  });
  const { router } = mountApplication('/feedback/7?scope=MINE&tab=evidence');
  const queue = await screen.findByRole('link', { name: '问题队列与处理' });
  fireEvent.click(queue);
  await waitFor(() => expect(router.state.location.pathname).toBe('/feedback'));
  expect(router.state.location.search).toBe('?scope=MINE');
  expect(router.state.location.state).toMatchObject({ feedbackFocus: '7' });
  await act(() => router.navigate('/iam/roles/new', { state: { returnSearch: 'pageNum=2' } }));
  fireEvent.click(await screen.findByRole('link', { name: '角色与功能权限' }));
  await waitFor(() => expect(router.state.location.pathname).toBe('/iam/roles'));
  expect(router.state.location.search).toBe('?pageNum=2');
});

/**
 * 工作台可切到不同权限下的后台。逐个核对深链使用的最小菜单权限与实际页面标题，
 * 业务接口故障时仍可使用账号菜单离开，避免只渲染加载占位就判定成功。
 */
it.each([
  ['/dashboard', 'dashboard', '总览'],
  ['/iam/users', 'users', '人员管理'],
  ['/iam/departments', 'departments', '部门管理'],
  ['/iam/audit', 'audit', '权限审计'],
  ['/iam/output-rules', 'output-rules', '输出限制规则'],
  ['/iam/grants', 'grants', '授权管理'],
  ['/iam/access-requests', 'access-requests', '访问申请'],
  ['/my-access', 'my-access', '我的访问范围'],
  ['/my-requests', 'my-requests', '我的申请'],
  ['/datasources', 'sources', '数据源管理'],
  ['/sources-dashboard', 'sources-dashboard', '接入概览'],
  ['/collections?source=1&task=7', 'collections', '采集记录'],
  ['/collections/changes?source=1&taskId=7', 'collections', '结构变化'],
  ['/catalog', 'catalog', '元数据目录'],
  ['/catalog/7?source=1', 'catalog', '对象结构'],
  ['/business-notes?source=1&edit=new', 'business-notes', '新增业务说明'],
  ['/business-notes?source=1&edit=7', 'business-notes', '编辑业务说明'],
  ['/governance-dashboard', 'governance-dashboard', '治理概览'],
  ['/governance', 'governance', '治理工作台'],
  ['/governance/7?source=1', 'governance', '表治理'],
  ['/knowledge-dashboard', 'knowledge-dashboard', '知识概览'],
  ['/knowledge', 'knowledge', '知识文档'],
  ['/knowledge/plans/new?source=1', 'knowledge', '文档规划'],
  ['/knowledge/7?source=1', 'knowledge', '文档详情'],
  ['/test-cases?source=1&testId=7', 'test-cases', '标准题详情'],
  ['/releases?source=1&bindingId=7', 'releases', '发布与版本'],
  ['/releases/7?source=1', 'releases', '发布任务'],
  ['/releases/versions/7?source=1', 'releases', '生效版本'],
  ['/feedback-dashboard', 'feedback-dashboard', '反馈概览'],
  ['/feedback', 'feedback', '问题队列与处理'],
  ['/feedback/7?tab=evidence', 'feedback', '反馈详情'],
  ['/model-overview', 'diagnostics', '模型运行概览'],
  ['/models', 'models', '模型配置'],
  ['/diagnostics', 'diagnostics', '调用记录与故障'],
])(
  '仅授予 %s 对应页面权限时能进入并保留导航',
  { timeout: 20000 },
  async (path, permission, title) => {
    vi.mocked(api).mockResolvedValueOnce({
      userId: '1',
      displayName: '测试用户',
      permissionCodes: [permission + '.view'],
    });
    mountApplication(path);
    await screen.findByRole('menu', { name: '后台管理菜单' });
    // 让真实懒加载模块先完成导入，冷启动时的转换耗时不占用页面渲染断言的四秒窗口。
    await act(async () => {
      // 等待异步依赖和 React 提交，不用固定休眠掩盖导航失败。
      await vi.dynamicImportSettled();
    });
    await waitFor(() => {
      // 深链和主列表分别使用实际页面名称，模块导入出错时外壳不能丢失。
      expect(document.title).toBe(title + ' · DataOcean');
      expect(screen.queryByText('正在加载页面')).toBeNull();
      expect(screen.getByRole('button', { name: /用户菜单/ })).toBeVisible();
    }, pageLoad);
  },
);

/**
 * 登录完成后以问数为落点，权限只限制实际操作。
 */
it('普通登录直接进入问数工作台', async () => {
  vi.mocked(api).mockImplementationOnce(async () => {
    throw new ApiError(401001, '请先登录');
  });
  const { router } = mountApplication('/login');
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
    const { cache } = mountApplication('/iam/roles');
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
    const { cache } = mountApplication('/iam/roles/new');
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
