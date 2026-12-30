import { App, ConfigProvider, Form, Input } from 'antd';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../../../src/shared/api';
import { SessionContext } from '../../../src/shared/session';
import { renderPage } from '../../helpers/renderPage';
import { PersonEditor } from '../../../src/modules/iam/UserDialogs';

// 默认使用空选项，手机号场景再补齐部门和预览数据。
vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  /**
   * 不执行真实新增或预览命令。
   */
  api: vi.fn(async () => []),
}));

/**
 * 还原部门与预览模拟，避免影响其他表单场景。
 */
afterEach(() => {
  vi.mocked(api).mockReset();
});

/**
 * 新增和编辑均在核对前检查手机号，邮箱有效时也不能放行无效号码。
 */
it.each(['新增', '编辑'])('%s人员独立校验手机号并保留合法国际号码', async (mode) => {
  const department = { id: '1', code: 'A', name: '测试部门', lifecycle: 'ENABLED' };
  const person = {
    // 现有人员的版本和身份。
    id: '7',
    version: 1,
    displayName: '测试人员',
    username: 'demo',
    displayStatus: 'ENABLED',
    // 当前归属不发生变化。
    primaryDepartment: department,
    secondaryDepartments: [],
    roles: [],
  };
  const creating = mode === '新增';
  const path = creating ? '/iam/users/impact-preview' : '/iam/users/7/impact-preview';
  /**
   * 仅模拟部门选择和非秘密预览，核对框打开后不执行正式提交。
   */
  vi.mocked(api).mockImplementation(async (url) => {
    if (url === path) return { changes: [], warnings: [], affected: [] };
    return [department];
  });
  renderPage(<PersonEditor person={creating ? null : person} close={vi.fn()} />, '/iam/users', [
    'users.view',
  ]);
  if (creating) {
    // 填齐所有必填字段，让手机号成为唯一错误。
    fireEvent.change(screen.getByLabelText('姓名'), { target: { value: person.displayName } });
    fireEvent.change(screen.getByLabelText('登录名'), { target: { value: person.username } });
    fireEvent.change(screen.getByLabelText('初始密码'), { target: { value: 'fixture8' } });
    fireEvent.mouseDown(screen.getByLabelText('主部门'));
    fireEvent.click(
      await screen.findByText(department.name, { selector: '.ant-select-item-option-content' }),
    );
  }
  const phone = screen.getByLabelText('手机号');
  fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'demo@example.org' } });
  fireEvent.change(phone, { target: { value: '123' } });
  fireEvent.click(screen.getByText('核对并保存'));
  await screen.findByText('请输入正确的手机号');
  expect(api).not.toHaveBeenCalledWith(path, expect.anything());
  fireEvent.change(phone, { target: { value: ' +14155552671 ' } });
  fireEvent.click(screen.getByText('核对并保存'));
  await waitFor(() =>
    expect(api).toHaveBeenCalledWith(
      path,
      expect.objectContaining({
        body: expect.objectContaining({
          proposal: expect.objectContaining({ phone: '+14155552671' }),
        }),
      }),
    ),
  );
});

/**
 * 页面查询和编辑弹窗同时包含姓名字段，标签必须定位到各自的输入框。
 */
describe('人员表单标签', () => {
  /**
   * 重现同名字段共存的情况，防止弹窗标签或首个错误定位到背景查询区。
   */
  it('同名查询字段存在时，编辑标签仍关联弹窗内的姓名控件', () => {
    const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <App>
          <QueryClientProvider client={cache}>
            <SessionContext.Provider
              value={{
                // 只测试资料编辑控件，无角色授予能力。
                userId: 'test-user',
                // 当前验收登录名。
                username: 'test',
                // 当前展示名称。
                displayName: '验收人员',
                // 当前人员版本。
                version: 1,
                // 已完成必要改密。
                mustChangePassword: false,
                // 此处不开放管理动作。
                permissionCodes: [],
                // 当前安全修订。
                securityVersion: '1',
              }}
            >
              {/* 同名背景字段保留默认标识，暴露编辑器缺少命名空间时的标签冲突。 */}
              <Form>
                <Form.Item name="displayName" label="查询姓名">
                  <Input />
                </Form.Item>
              </Form>
              <PersonEditor person={null} close={vi.fn()} />
            </SessionContext.Provider>
          </QueryClientProvider>
        </App>
      </ConfigProvider>,
    );
    const field = screen.getByLabelText('姓名', { exact: true });
    expect(field.closest('[role="dialog"]')).not.toBeNull();
    expect(field).not.toBe(screen.getByLabelText('查询姓名'));
  });
});
