import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { UsersPage } from '../../../src/modules/iam/UsersPage';
import { RolesPage } from '../../../src/modules/iam/RolesPage';
import { DepartmentsPage } from '../../../src/modules/iam/DepartmentsPage';
import { UserActionDialog } from '../../../src/modules/iam/UserDialogs';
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

const main = {
  id: '1',
  version: 3,
  code: 'HQ',
  name: '巡检中心',
  lifecycle: 'ENABLED',
  selectable: true,
  children: [],
  matched: true,
};
const lab = { ...main, id: '2', name: '监测组', code: 'LAB' };
const person = {
  id: '17',
  version: 5,
  username: 'sample',
  displayName: '测试专员',
  primaryDepartment: main,
  secondaryDepartments: [lab],
  displayStatus: 'ENABLED',
  roles: [],
  matchingMemberships: [{ id: '13', primary: false, department: lab }],
};
const role = {
  id: '5',
  version: 3,
  name: '数据查阅',
  lifecycle: 'ENABLED',
  memberCount: 21,
  permissionCodes: ['query.view'],
};
const data = { items: [person], total: 21, pageNum: 1, pageSize: 10 };
const routes = () => vi.mocked(api).mock.calls.map(([path]) => decodeURIComponent(path));

/**
 * 列表、当前版本详情与选择目录分别返回真实界面使用的形状。
 */
function load() {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/iam/departments/tree')) return [main, lab];
    if (path.startsWith('/iam/department-options')) return [main, lab];
    if (path.startsWith('/iam/role-options') || path === '/iam/permissions') return [];
    if (path.startsWith('/iam/roles?')) return { ...data, items: [role] };
    if (path === '/iam/roles/5') return role;
    if (path === '/iam/users/17') return person;
    if (path === '/iam/departments/2') return { ...lab, directMemberCount: 21 };
    if (path.endsWith('/impact-preview')) return preview;
    if (path.includes('user-options')) return [person];
    return data;
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '17' });
}

/**
 * 搜索与重置都要清除旧页码，详情和返回应保留正在浏览的结果集。
 */
it('角色条件、已分配成员搜索和分页各自独立', async () => {
  load();
  renderPage(<RolesPage />, '/iam/roles?pageNum=2', ['roles.view', 'users.view']);
  const filter = screen.getByLabelText('角色名称');
  fireEvent.change(filter, { target: { value: '查阅' } });
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await waitFor(() => expect(routes().some((path) => path.includes('name=查阅'))).toBe(true));
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  expect(filter).toHaveValue('');
  fireEvent.click(await screen.findByRole('button', { name: /查看 数据查阅 的已分配人员/ }));
  const modal = within(await screen.findByRole('dialog'));
  const input = await modal.findByLabelText('姓名');
  fireEvent.change(input, { target: { value: '专员' } });
  fireEvent.click(modal.getByRole('button', { name: '查询' }));
  await waitFor(() =>
    expect(routes().some((path) => path.includes('/members?') && path.includes('专员'))).toBe(true),
  );
  fireEvent.click(modal.getByRole('button', { name: '重置' }));
  expect(input).toHaveValue('');
  fireEvent.click(modal.getByText('2'));
  await waitFor(() =>
    expect(routes().some((path) => path.includes('/members?') && path.includes('pageNum=2'))).toBe(
      true,
    ),
  );
  fireEvent.click(modal.getByText('测试专员'));
  await waitFor(() => expect(routes()).toContain('/iam/users/17'));
});

it('人员列表切换页码后重置筛选，编辑先取得最新资料，读取失败不打开旧表单', async () => {
  load();
  renderPage(<UsersPage />, '/iam/users?username=sample&pageNum=2', [
    'users.view',
    'users.edit',
    'departments.view',
  ]);
  await screen.findByText(person.displayName);
  const name = screen.getByLabelText('姓名');
  fireEvent.change(name, { target: { value: '测试' } });
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await waitFor(() =>
    expect(routes().some((path) => path.includes('displayName=测试'))).toBe(true),
  );
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  // Ant Design 重置后重新挂载输入框，验证当前可见控件。
  await waitFor(() => expect(screen.getByLabelText('姓名')).toHaveValue(''));
  expect(screen.getByLabelText('登录名')).toHaveValue('');
  fireEvent.click(screen.getByText('2'));
  await waitFor(() =>
    expect(routes().some((path) => path.startsWith('/iam/users?pageNum=2'))).toBe(true),
  );
  const edit = await screen.findByRole('button', { name: '编辑' });
  vi.mocked(api).mockRejectedValueOnce(new ApiError(403003, '当前不能编辑'));
  fireEvent.click(edit);
  await waitFor(() => expect(routes()).toContain('/iam/users/17'));
  expect(screen.queryByRole('dialog')).toBeNull();
  fireEvent.click(edit);
  const modal = within(await screen.findByRole('dialog'));
  await waitFor(() => expect(modal.getByDisplayValue(person.displayName)).toBeVisible());
  fireEvent.click(modal.getByRole('button', { name: '取消' }));
});

it('部门只移出本部门兼任，按关系编号和人员修订核对', async () => {
  load();
  renderPage(<DepartmentsPage />, '/iam/departments?department=2&tab=members', [
    'departments.view',
    'departments.remove-member',
  ]);
  await screen.findByText(person.displayName);
  fireEvent.click(screen.getByText('仅直属'));
  await waitFor(() =>
    expect(routes().some((p) => p.includes('includeDescendants=false'))).toBe(true),
  );
  const filter = screen.getByLabelText('姓名');
  fireEvent.change(filter, { target: { value: '专员' } });
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await waitFor(() => expect(routes().some((p) => p.includes('displayName=专员'))).toBe(true));
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  expect(filter).toHaveValue('');
  fireEvent.click(await screen.findByRole('button', { name: '移出兼任' }));
  const modal = within(await screen.findByRole('dialog'));
  fireEvent.change(modal.getByLabelText('操作原因'), { target: { value: '兼任结束' } });
  fireEvent.click(modal.getByRole('button', { name: '核对影响' }));
  fireEvent.click(await screen.findByRole('button', { name: '确认移出兼任' }));
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0]).toMatchObject([
    '/iam/departments/2/memberships/13/end',
    'POST',
    { userExpectedVersion: 5, expectedVersion: 3, reason: '兼任结束' },
    'departments.remove-member',
    expect.any(String),
  ]);
});

it('恢复人员前必须复核已有归属，不擅自申请调岗和权限变更', async () => {
  load();
  const close = vi.fn();
  renderPage(
    <UserActionDialog
      action="enable"
      person={{ ...person, displayStatus: 'DISABLED' }}
      close={close}
    />,
    '/iam/users',
    ['users.enable'],
  );
  const modal = within(await screen.findByRole('dialog'));
  const next = modal.getByRole('button', { name: '核对影响' });
  await waitFor(() => expect(next).toBeEnabled());
  fireEvent.change(modal.getByLabelText('恢复原因'), { target: { value: '完成复核' } });
  fireEvent.click(next);
  await modal.findByText('请完成恢复前复核');
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(modal.getByRole('checkbox'));
  fireEvent.click(next);
  fireEvent.click(await screen.findByRole('button', { name: '确认复核并恢复人员' }));
  await waitFor(() => expect(close).toHaveBeenCalled());
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    expectedVersion: 5,
    reviewedAccess: true,
    membership: { primaryDepartmentId: '1', secondaryDepartmentIds: ['2'] },
  });
});
