import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, resetCsrf } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { LoginPage } from '../../../src/modules/iam/LoginPage';

// 仅替换认证请求，保留真实的表单和帮助弹窗。
vi.mock('../../../src/shared/api', () => ({ api: vi.fn(), resetCsrf: vi.fn() }));

/**
 * 每个场景独立指定公开联系入口，不继承本机配置。
 */
afterEach(() => {
  vi.unstubAllEnvs();
});

/**
 * 查看帮助时不提交表单，切换到密码重置说明后仍能回到原登录表单。
 */
it('未配置联系方式时显示账号发放部门，关闭帮助保留输入', async () => {
  vi.stubEnv('VITE_LOGIN_SUPPORT', undefined);
  renderPage(<LoginPage done={vi.fn()} />, '/login', []);
  const username = screen.getByLabelText('登录名');
  fireEvent.change(username, { target: { value: 'demo' } });

  // 两个入口各自解释对应操作，不提供自助重置。
  for (const name of ['登录帮助', '忘记密码']) {
    const trigger = screen.getByRole('button', { name });
    fireEvent.click(trigger);
    const dialog = within(await screen.findByRole('dialog', { name }));
    expect(dialog.getByText(/发放账号的部门/)).toBeInTheDocument();
    expect(dialog.getByText(name === '登录帮助' ? /登录名和密码/ : /核实身份/)).toBeInTheDocument();
    fireEvent.click(dialog.getByRole('button', { name: '关闭' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(username).toHaveValue('demo');
  }
  expect(api).not.toHaveBeenCalled();
});

/**
 * 登录前只能打开部署方提供的公开入口，不拼接表单内容。
 */
it.each([
  ['登录帮助', 'https://help.example.org/ticket', '前往服务台'],
  ['忘记密码', 'https://help.example.org/ticket', '前往服务台'],
  ['登录帮助', 'support@example.org', 'support@example.org'],
  ['忘记密码', 'support@example.org', 'support@example.org'],
])('%s 可直接使用公开联系方式 %s', async (name, contact, label) => {
  vi.stubEnv('VITE_LOGIN_SUPPORT', ' ' + contact + ' ');
  renderPage(<LoginPage done={vi.fn()} />, '/login', []);
  fireEvent.click(screen.getByRole('button', { name }));
  const link = await screen.findByRole('link', { name: label });
  if (contact.startsWith('https:')) {
    // 跳转到服务台时保留当前登录页。
    expect(link).toHaveAttribute('href', contact);
    expect(link).toHaveAttribute('target', '_blank');
    expect(link).toHaveAttribute('rel', 'noopener noreferrer');
  } else {
    // 邮箱地址同时可复制和唤起邮件客户端。
    expect(link).toHaveAttribute('href', 'mailto:' + contact);
  }
  expect(api).not.toHaveBeenCalled();
});

/**
 * 异常配置不阻断登录，也不生成可点击的错误地址。
 */
it.each([
  '  ',
  'https://',
  'https://bad host',
  'javascript:alert(1)',
  'https://user@example.org',
  'a@b.cn?cc=c@d.cn',
])('不支持的联系方式 %s 使用默认指引', async (contact) => {
  vi.stubEnv('VITE_LOGIN_SUPPORT', contact);
  renderPage(<LoginPage done={vi.fn()} />, '/login', []);
  fireEvent.click(screen.getByRole('button', { name: '忘记密码' }));
  const dialog = within(await screen.findByRole('dialog'));
  expect(dialog.queryByRole('link')).toBeNull();
  expect(dialog.getByText(/发放账号的部门/)).toBeInTheDocument();
});

it('登录被拒绝后保留账号，清空密码自动遮盖，重试成功后再轮换会话', async () => {
  const done = vi.fn().mockResolvedValue(undefined);
  vi.mocked(api).mockRejectedValueOnce(new Error('登录未完成，请重试')).mockResolvedValueOnce({});
  renderPage(<LoginPage done={done} />, '/login', []);
  const name = screen.getByLabelText('登录名');
  const password = screen.getByPlaceholderText('请输入密码');
  fireEvent.change(name, { target: { value: 'fixture' } });
  fireEvent.change(password, { target: { value: 'synthetic' } });
  const toggle = screen.getByRole('button', { name: '显示密码' });
  await waitFor(() => expect(toggle).toBeEnabled());
  fireEvent.click(toggle);
  expect(screen.getByPlaceholderText('请输入密码')).toHaveAttribute('type', 'text');
  fireEvent.submit(name.closest('form')!);
  await screen.findByText('登录未完成，请重试');
  expect(name).toHaveValue('fixture');
  expect(resetCsrf).not.toHaveBeenCalled();
  expect(done).not.toHaveBeenCalled();
  fireEvent.change(password, { target: { value: '' } });
  fireEvent.change(password, { target: { value: 'new-fixture' } });
  expect(password).toHaveAttribute('type', 'password');
  fireEvent.submit(name.closest('form')!);
  await waitFor(() => expect(done).toHaveBeenCalledOnce());
  expect(resetCsrf).toHaveBeenCalledOnce();
});
