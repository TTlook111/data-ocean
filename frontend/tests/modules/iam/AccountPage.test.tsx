import { App, ConfigProvider } from 'antd';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { describe, expect, it, vi } from 'vitest';
import { AccountPage } from '../../../src/modules/iam/AccountPage';
import type { Person } from '../../../src/modules/iam/types';
import { api, ApiError, mutation } from '../../../src/shared/api';

// 本组组件测试只模拟本人读取，不执行真实账号写入。
vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  api: vi.fn(async () => ({
    id: '1',
    version: 1,
    displayName: '测试人员',
    username: 'test',
    displayStatus: 'ENABLED',
    primaryDepartment: null,
    secondaryDepartments: [],
    roles: [],
    phone: null,
    email: null,
  })),
  mutation: vi.fn(async () => ({ targetId: '1', version: 2 })),
}));

/**
 * 每个场景使用独立查询缓存，避免名片和编辑状态跨用例保留。
 */
function renderAccount() {
  const expired = vi.fn();
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  // 真实历史栈允许分别验证中止后退、再次后退和前进重访。
  const router = createMemoryRouter(
    [
      { path: '/dashboard', element: <p>总览</p> },
      { path: '/account', element: <AccountPage expired={expired} /> },
      { path: '/login', element: <p>重新登录</p> },
    ],
    { initialEntries: ['/dashboard', '/account'] },
  );
  // jsdom 不执行原生动画，关闭动效以核对表单状态和卸载结果。
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return { cache, router, expired };
}

/**
 * 取消后退保留输入，明确放弃才回到上一个历史条目，前进不会恢复已放弃的草稿。
 */
it('后退时保护联系方式，继续编辑后仍能放弃并返回', async () => {
  const { router } = renderAccount();
  fireEvent.click(await screen.findByRole('button', { name: '编辑联系方式' }));
  fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'draft@example.test' } });
  await act(() => router.navigate(-1));
  fireEvent.click(await screen.findByRole('button', { name: '继续编辑' }));
  expect(screen.getByLabelText('邮箱')).toHaveValue('draft@example.test');

  // 第二次后退应沿原历史方向放行，不能额外压入账号页。
  await act(() => router.navigate(-1));
  fireEvent.click(await screen.findByRole('button', { name: '放弃修改' }));
  expect(await screen.findByText('总览')).toBeVisible();
  await act(() => router.navigate(1));
  fireEvent.click(await screen.findByRole('button', { name: '编辑联系方式' }));
  expect(screen.getByLabelText('邮箱')).toHaveValue('');
  await act(() => router.navigate(-1));
  expect(await screen.findByText('总览')).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 姓名首字可能占两个 UTF-16 码元，名片还需完整展示本人归属和全部角色。
 */
it('头像保留生僻姓氏，名片同时展示主兼任部门和多个角色', async () => {
  // 使用扩展区汉字开头的姓名，区分头像首字和完整姓名。
  vi.mocked(api).mockResolvedValueOnce({
    displayName: '𠮷明',
    username: 'jiming',
    displayStatus: 'ENABLED',
    primaryDepartment: { id: '1', name: '研发部' },
    secondaryDepartments: [{ id: '2', name: '运营部' }],
    roles: [
      { id: '1', name: '数据管理员' },
      { id: '2', name: '业务审核员' },
    ],
  });
  renderAccount();

  // 只检查名片内的独立文本，防止完整姓名或其他区域误命中。
  const profile = within(await screen.findByRole('region', { name: '基本信息' }));
  expect(profile.getByText('𠮷')).toBeVisible();
  expect(profile.getByRole('heading', { name: '𠮷明' })).toBeVisible();
  expect(profile.getByText('登录名 jiming')).toBeVisible();
  expect(profile.getByText('正常')).toBeVisible();
  expect(profile.getByText('研发部')).toBeVisible();
  expect(profile.getByText('运营部')).toBeVisible();
  expect(profile.getByText('数据管理员')).toBeVisible();
  expect(profile.getByText('业务审核员')).toBeVisible();
});

/**
 * 没有额外组织、角色和联系资料时，区分未分配与未填写。
 */
it('名片和联系方式保留各自的空值提示', async () => {
  renderAccount();
  const profile = within(await screen.findByRole('region', { name: '基本信息' }));
  expect(profile.getByText('无兼任部门')).toBeVisible();
  expect(profile.getByText('未分配角色')).toBeVisible();
  const contact = within(screen.getByRole('region', { name: '联系方式' }));
  expect(contact.getAllByText('未填写')).toHaveLength(2);
});

/**
 * 从安全区进入改密时只显示密码字段，取消后再次打开不应带出上次输入。
 */
it('修改密码入口打开专用弹窗，取消后清空输入', async () => {
  renderAccount();
  const security = within(await screen.findByRole('region', { name: '账号安全' }));
  const edit = security.getByRole('button', { name: '修改密码' });
  fireEvent.click(edit);
  const dialog = within(await screen.findByRole('dialog', { name: '修改密码' }));
  // 弹窗挂载后才完成定位，等输入框可见再操作。
  await waitFor(() => expect(dialog.getByLabelText('新密码')).toBeVisible());
  expect(dialog.getByLabelText('确认新密码')).toBeVisible();
  fireEvent.change(dialog.getByLabelText('原密码'), { target: { value: '取消前的临时输入' } });
  fireEvent.click(dialog.getByRole('button', { name: /取\s*消/ }));
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

  // 再次通过同一入口打开，核对表单清理结果。
  fireEvent.click(edit);
  expect(await screen.findByLabelText('原密码')).toHaveValue('');
});

/**
 * 密码错误应定位到对应字段，只有改密成功才清空表单并重新核验身份。
 */
it('改密核对原密码、重复值与服务端拒绝，修正后重新登录', async () => {
  const { expired } = renderAccount();
  fireEvent.click(await screen.findByRole('button', { name: '修改密码' }));
  const submit = screen.getByRole('button', { name: '确认修改' });
  const current = screen.getByLabelText('原密码');
  const next = screen.getByLabelText('新密码');
  const confirm = screen.getByLabelText('确认新密码');
  // 使用合成值，先核对本地相同密码拒绝，不访问改密接口。
  fireEvent.change(current, { target: { value: 'example101' } });
  fireEvent.change(next, { target: { value: 'example101' } });
  fireEvent.click(submit);
  expect(await screen.findByText('新密码不能与原密码相同')).toBeVisible();
  expect(api).toHaveBeenCalledTimes(1);

  // 服务端拒绝只提示相应字段，不能提前退出登录。
  fireEvent.change(next, { target: { value: 'example202' } });
  fireEvent.change(confirm, { target: { value: 'example202' } });
  vi.mocked(api).mockRejectedValueOnce(new ApiError(400101, '原密码不正确'));
  fireEvent.click(submit);
  await waitFor(() => {
    // 以字段实际进入错误态为准，避开表单异步校验的过渡节点。
    expect(current).toBeInvalid();
    expect(screen.getByText('原密码不正确')).toBeVisible();
  });
  fireEvent.change(current, { target: { value: 'example303' } });
  // 同一条拒绝同时提及原密码和新密码，只应要求修改新密码。
  vi.mocked(api).mockRejectedValueOnce(new ApiError(409106, '新密码不能与原密码相同'));
  fireEvent.click(submit);
  await waitFor(() => {
    // 等服务端第二次拒绝落到新密码框，避免误读本地同名提示。
    expect(api).toHaveBeenCalledTimes(3);
    expect(next).toBeInvalid();
    expect(current).toBeValid();
    expect(screen.getByText('新密码不能与原密码相同')).toBeVisible();
  });
  expect(expired).not.toHaveBeenCalled();
  fireEvent.change(next, { target: { value: 'example404' } });
  fireEvent.change(confirm, { target: { value: 'example404' } });
  fireEvent.click(submit);
  await waitFor(() => expect(expired).toHaveBeenCalledOnce());
  expect(screen.queryByLabelText('新密码')).toBeNull();
});

/**
 * 联系方式没有实际变化时不能提交，放弃提示默认保留草稿。
 */
describe('本人联系方式', () => {
  /**
   * 登录态失效优先于编辑保护，不给下次访问留下输入。
   */
  it('登录失效时直接退出编辑', async () => {
    const { router } = renderAccount();
    fireEvent.click(await screen.findByRole('button', { name: '编辑联系方式' }));
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'draft@example.test' } });
    await act(() => router.navigate('/login', { replace: true }));
    expect(await screen.findByText('重新登录')).toBeVisible();
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  /**
   * 保存未完成时拦住后退，失败允许原地修改或明确取消，不重放提交。
   */
  it('保存中后退保持原位，服务端拒绝后能独立放弃草稿', async () => {
    const { router } = renderAccount();
    let rejectSave!: (error: Error) => void;
    // 手动控制回执时间，保证后退发生在请求发出和收到拒绝之间。
    vi.mocked(mutation).mockImplementationOnce(
      () =>
        new Promise((_, reject) => {
          rejectSave = reject;
        }),
    );
    fireEvent.click(await screen.findByRole('button', { name: '编辑联系方式' }));
    const email = screen.getByLabelText('邮箱');
    fireEvent.change(email, { target: { value: 'draft@example.test' } });
    const save = screen.getByRole('button', { name: /保\s*存/ });
    await waitFor(() => expect(save).toBeEnabled());
    fireEvent.click(save);
    await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
    await act(() => router.navigate(-1));
    expect(router.state.location.pathname).toBe('/account');
    expect(screen.queryByText('放弃修改')).toBeNull();
    rejectSave(new ApiError(400001, '校验失败', [{ field: 'email', message: '此邮箱已被使用' }]));
    expect(await screen.findByText('此邮箱已被使用')).toBeVisible();

    // 普通故障保留草稿，放弃只关闭弹窗，不继续之前被阻止的导航。
    fireEvent.change(email, { target: { value: 'new@example.test' } });
    vi.mocked(mutation).mockRejectedValueOnce(new Error('暂时无法保存'));
    fireEvent.click(save);
    expect(await screen.findByText('暂时无法保存')).toBeVisible();
    expect(email).toHaveValue('new@example.test');
    fireEvent.click(screen.getByRole('button', { name: /取\s*消/ }));
    fireEvent.click(await screen.findByText('放弃修改'));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(router.state.location.pathname).toBe('/account');
    expect(mutation).toHaveBeenCalledTimes(2);
  });

  /**
   * 断线重读失败不丢输入，恢复后不能把旧草稿当成基于新版本的修改。
   */
  it('资料重读失败后原位重试，保留草稿和打开时的版本', async () => {
    const { cache } = renderAccount();
    fireEvent.click(await screen.findByRole('button', { name: '编辑联系方式' }));
    const dialog = within(await screen.findByRole('dialog', { name: '编辑联系方式' }));
    fireEvent.change(dialog.getByLabelText('邮箱'), { target: { value: 'draft@example.test' } });
    const save = dialog.getByRole('button', { name: /保\s*存/ });
    await waitFor(() => expect(save).toBeEnabled());

    // 模拟后台自动刷新失败，原弹窗应继续可见且不能提交。
    vi.mocked(api).mockRejectedValueOnce(new ApiError(503001, '服务暂时不可用'));
    await act(() => cache.invalidateQueries({ queryKey: ['account'] }));
    const retry = await screen.findByRole('button', { name: '重新加载' });
    expect(dialog.getByLabelText('邮箱')).toHaveValue('draft@example.test');
    expect(save).toBeDisabled();

    // 重新读取时服务端已有新版本，保存请求仍使用原版本接受并发校验。
    vi.mocked(api).mockResolvedValueOnce({
      ...cache.getQueryData<Person>(['account']),
      version: 2,
      email: 'updated@example.test',
    });
    fireEvent.click(retry);
    await waitFor(() => expect(save).toBeEnabled());
    expect(dialog.getByLabelText('邮箱')).toHaveValue('draft@example.test');
    fireEvent.click(save);
    await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
    expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
      expectedVersion: 1,
      email: 'draft@example.test',
    });
  });

  /**
   * 失权后即使再次取得本人资料，也不能重新显示旧弹窗或草稿。
   */
  it('读取被拒时销毁草稿，恢复权限后重新打开显示当前值', async () => {
    const { cache } = renderAccount();
    fireEvent.click(await screen.findByRole('button', { name: '编辑联系方式' }));
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'draft@example.test' } });
    vi.mocked(api).mockRejectedValueOnce(new ApiError(403003, '无权读取'));
    await act(() => cache.invalidateQueries({ queryKey: ['account'] }));
    expect(await screen.findByText('当前无权查看这些内容')).toBeVisible();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();

    // 模拟恢复权限后的正常读取。
    await act(() => cache.invalidateQueries({ queryKey: ['account'] }));
    const edit = await screen.findByRole('button', { name: '编辑联系方式' });
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    fireEvent.click(edit);
    expect(screen.getByLabelText('邮箱')).toHaveValue('');
  });

  /**
   * 切换登录人员时，即使两人资料版本相同也不能继承上一人的草稿。
   */
  it('切换账号后只显示新账号的联系方式', async () => {
    const { cache } = renderAccount();
    fireEvent.click(await screen.findByRole('button', { name: '编辑联系方式' }));
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'draft@example.test' } });

    // 本人查询更新为另一账号，旧表单必须随原人员一起卸载。
    vi.mocked(api).mockResolvedValueOnce({
      ...cache.getQueryData<Person>(['account']),
      id: '2',
      displayName: '另一人员',
      email: 'other@example.test',
    });
    await act(() => cache.invalidateQueries({ queryKey: ['account'] }));
    expect(await screen.findByText('另一人员')).toBeVisible();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '编辑联系方式' }));
    expect(screen.getByLabelText('邮箱')).toHaveValue('other@example.test');
  });

  /**
   * 个人中心和后台共用格式，不能借国际前缀绕过大陆号码校验。
   */
  it('无效手机号阻止保存，修正为带区号的大陆号码后提交去空格结果', async () => {
    renderAccount();
    await screen.findByText('测试人员');
    fireEvent.click(screen.getByRole('button', { name: '编辑联系方式' }));
    const phone = screen.getByLabelText('手机号');
    const save = screen.getByRole('button', { name: /保\s*存/ });
    fireEvent.change(phone, { target: { value: '+8612345678901' } });
    fireEvent.click(save);
    await screen.findByText('请输入正确的手机号');
    expect(mutation).not.toHaveBeenCalled();
    fireEvent.change(phone, { target: { value: ' +8613800138000 ' } });
    fireEvent.click(save);
    await waitFor(() => expect(mutation).toHaveBeenCalledTimes(1));
    expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({ phone: '+8613800138000' });
  });

  /**
   * 首次挂载前的回填不能丢失，编辑手机号须保留已有邮箱。
   */
  it.each([
    ['13800138001', '13800138001'],
    ['', null],
    ['   ', null],
  ] as const)('首次打开显示已有联系方式，手机号改为「%s」后保留邮箱', async (input, saved) => {
    vi.mocked(api).mockResolvedValueOnce({
      id: '1',
      version: 1,
      displayName: '测试人员',
      username: 'test',
      displayStatus: 'ENABLED',
      primaryDepartment: null,
      secondaryDepartments: [],
      roles: [],
      phone: '13800138000',
      email: 'kept@example.test',
    });
    renderAccount();
    await screen.findByText('测试人员');
    fireEvent.click(screen.getByRole('button', { name: '编辑联系方式' }));
    expect(screen.getByLabelText('手机号')).toHaveValue('13800138000');
    expect(screen.getByLabelText('邮箱')).toHaveValue('kept@example.test');
    fireEvent.click(screen.getByRole('button', { name: /取\s*消/ }));
    await waitFor(() => expect(screen.queryByLabelText('邮箱')).not.toBeInTheDocument());
    fireEvent.click(screen.getByRole('button', { name: '编辑联系方式' }));
    expect(screen.getByLabelText('手机号')).toHaveValue('13800138000');
    expect(screen.getByLabelText('邮箱')).toHaveValue('kept@example.test');
    fireEvent.change(screen.getByLabelText('手机号'), { target: { value: input } });
    await waitFor(() => expect(screen.getByRole('button', { name: /保\s*存/ })).toBeEnabled());
    fireEvent.click(screen.getByRole('button', { name: /保\s*存/ }));
    await waitFor(() => expect(mutation).toHaveBeenCalled());
    expect(vi.mocked(mutation).mock.calls[0][2]).toEqual({
      expectedVersion: 1,
      phone: saved,
      email: 'kept@example.test',
    });
  });

  /**
   * 修改后恢复原值属于无变化，取消时直接退出。
   */
  it('恢复原值后取消不再确认放弃', async () => {
    renderAccount();
    await screen.findByText('测试人员');
    fireEvent.click(screen.getByRole('button', { name: '编辑联系方式' }));
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'draft@example.test' } });
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: '' } });
    expect(screen.getByRole('button', { name: /保\s*存/ })).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: /取\s*消/ }));
    await waitFor(() => expect(screen.queryByLabelText('邮箱')).not.toBeInTheDocument());
    expect(screen.queryByRole('button', { name: '继续编辑' })).not.toBeInTheDocument();
  });

  /**
   * 只打开表单不会产生可保存的修改。
   */
  it('没有实际修改时禁用保存', async () => {
    renderAccount();
    await screen.findByText('测试人员');
    fireEvent.click(screen.getByRole('button', { name: '编辑联系方式' }));
    expect(screen.getByRole('button', { name: /保\s*存/ })).toBeDisabled();
  });

  /**
   * 取消已改动的联系方式须确认，继续编辑保留原输入。
   */
  it('取消真实改动时确认并保留草稿', async () => {
    renderAccount();
    await screen.findByText('测试人员');
    fireEvent.click(screen.getByRole('button', { name: '编辑联系方式' }));
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'draft@example.test' } });
    fireEvent.click(screen.getByRole('button', { name: /取\s*消/ }));
    fireEvent.click(await screen.findByRole('button', { name: '继续编辑' }));
    await waitFor(() => expect(screen.getByLabelText('邮箱')).toHaveValue('draft@example.test'));
  });
});
