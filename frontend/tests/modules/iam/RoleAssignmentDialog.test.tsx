import { App, ConfigProvider } from 'antd';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { RoleAssignmentDialog, UserActionDialog } from '../../../src/modules/iam/UserDialogs';
import type { Person } from '../../../src/modules/iam/types';

// 仅模拟本次角色选项与写请求，真实权限仍由独立接口用例验收。
vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(async () => ({ targetId: '1' })),
}));

/**
 * 初始已选项在切换搜索结果后仍须保留，停用普通角色允许移出。
 */
const existingRole = {
  id: '10',
  version: 2,
  name: '原有角色',
  lifecycle: 'DISABLED',
  containsProtected: false,
  selectable: false,
  selected: true,
};

/**
 * 新搜索结果使用不同角色，防止只验证同一组选项的表面勾选。
 */
const candidateRole = {
  id: '20',
  version: 4,
  name: '新角色',
  lifecycle: 'ENABLED',
  containsProtected: false,
  selectable: true,
  selected: false,
};

/**
 * 人员版本只来自详情，用于提交并发检查。
 */
const person: Person = {
  id: '1',
  version: 3,
  username: 'test',
  displayName: '测试人员',
  primaryDepartment: null,
  secondaryDepartments: [],
  roles: [existingRole],
  displayStatus: 'ENABLED',
};

/**
 * 场景独立设置选项结果，不在测试之间复用查询缓存。
 */
beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(api).mockImplementation(
    async <T,>(path: string): Promise<T> =>
      (path.includes('q=new') ? [candidateRole] : [existingRole]) as T,
  );
});

/**
 * 复用实际弹窗，关闭动效避免将动画等待当作组件行为。
 */
function openAssignment() {
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <RoleAssignmentDialog person={person} close={vi.fn()} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
}

/**
 * 覆盖曾导致已有角色无法移出、跨搜索选择丢失的完整提交内容。
 */
describe('个人角色分配', () => {
  /**
   * 角色读取失败时不允许提交旧选项，重试后仍可继续原选择。
   */
  it('读取失败时禁用保存并提供重试', async () => {
    vi.mocked(api).mockRejectedValueOnce(new Error('角色读取失败'));
    openAssignment();
    await screen.findByText('角色读取失败');
    expect(screen.getByRole('button', { name: /保\s*存/ })).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: /重\s*试/ }));
    await screen.findByRole('checkbox', { name: '原有角色（停用）' });
    await waitFor(() => expect(screen.getByRole('button', { name: /保\s*存/ })).toBeEnabled());
  });

  /**
   * 无匹配只影响可见清单，不能把后台已有角色当成被清空。
   */
  it('搜索无匹配时保留已有分配并显示明确空态', async () => {
    openAssignment();
    await screen.findByRole('checkbox', { name: '原有角色（停用）' });
    vi.mocked(api).mockResolvedValueOnce([]);
    const search = screen.getByRole('searchbox', { name: '搜索个人角色' });
    fireEvent.change(search, { target: { value: '无匹配' } });
    fireEvent.keyDown(search, { key: 'Enter', code: 'Enter' });
    await screen.findByText('没有匹配的角色');
    fireEvent.click(screen.getByRole('button', { name: /保\s*存/ }));
    await waitFor(() => expect(mutation).toHaveBeenCalled());
    expect(vi.mocked(mutation).mock.calls[0][2]).toEqual({
      // 保存原人员版本，不重新构造对象。
      expectedVersion: 3,
      // 清单无匹配时仍保留不可见角色。
      roles: [{ roleId: '10', version: 2 }],
    });
  });

  /**
   * 已停用的普通角色只能保留或移出，不被组件锁死。
   */
  it('可以移出已有停用普通角色', async () => {
    openAssignment();
    fireEvent.click(await screen.findByRole('checkbox', { name: '原有角色（停用）' }));
    fireEvent.click(screen.getByRole('button', { name: /保\s*存/ }));
    await waitFor(() => expect(mutation).toHaveBeenCalled());
    expect(vi.mocked(mutation).mock.calls[0][2]).toEqual({ expectedVersion: 3, roles: [] });
  });

  /**
   * 搜索结果不包含旧角色时，新增勾选不能无意取消旧分配。
   */
  it('搜索后勾选保留不可见的原有角色及其版本', async () => {
    openAssignment();
    await screen.findByRole('checkbox', { name: '原有角色（停用）' });
    const search = screen.getByRole('searchbox', { name: '搜索个人角色' });
    fireEvent.change(search, { target: { value: 'new' } });
    fireEvent.keyDown(search, { key: 'Enter', code: 'Enter' });
    fireEvent.click(await screen.findByRole('checkbox', { name: '新角色' }));
    fireEvent.click(screen.getByRole('button', { name: /保\s*存/ }));
    await waitFor(() => expect(mutation).toHaveBeenCalled());
    expect(vi.mocked(mutation).mock.calls[0][2]).toEqual({
      expectedVersion: 3,
      roles: [
        { roleId: '10', version: 2 },
        { roleId: '20', version: 4 },
      ],
    });
  });
});

/**
 * 受保护分配的初始选项来自人员详情，真实版本来自后续页或服务端并发校验。
 */
it.each(['原版本', '版本变化', '已归档'])('受保护分配核对第二页角色，%s', async (scenario) => {
  const first = Array.from({ length: 100 }, (_, index) => ({
    ...candidateRole,
    id: String(200 + index),
    name: '候选' + index,
  }));
  const last = {
    ...existingRole,
    version: scenario === '版本变化' ? 3 : 2,
    lifecycle: scenario === '已归档' ? 'ARCHIVED' : 'ENABLED',
  };
  const preview = vi.fn();
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.startsWith('/iam/roles?')) {
      // 已有角色只在第 101 项。
      const second = path.includes('pageNum=2');
      return { items: second ? [last] : first, pageNum: second ? 2 : 1, pageSize: 100, total: 101 };
    }
    preview(options?.body);
    return { changes: [], warnings: [], affected: [], reviewToken: 'review' };
  });
  renderPage(<UserActionDialog action="protected-roles" person={person} close={vi.fn()} />, '/', [
    'users.assign',
    'roles.protected',
  ]);
  const reason = screen.getByLabelText('操作原因');
  const check = screen.getByRole('button', { name: '核对影响' });
  await waitFor(() => expect(check).toBeEnabled());
  fireEvent.change(reason, { target: { value: '岗位调整' } });
  fireEvent.click(check);
  if (scenario !== '原版本') {
    // 无效时保留人选和原因，不自动改用其他版本。
    expect(
      await screen.findByText(scenario === '已归档' ? /原有角色.*不可用/ : /原有角色.*版本已变化/),
    ).toBeVisible();
    expect(reason).toHaveValue('岗位调整');
    expect(preview).not.toHaveBeenCalled();
    if (scenario === '已归档') return;
    fireEvent.click(check);
  }
  await waitFor(() =>
    expect(preview).toHaveBeenCalledWith({
      action: 'PROTECTED_ROLES',
      expectedVersion: person.version,
      proposal: { roles: [{ roleId: existingRole.id, version: last.version }], reason: '岗位调整' },
    }),
  );
  expect(mutation).not.toHaveBeenCalled();
});
