import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import {
  GrantsPage,
  MyAccessPage,
  DepartmentAccessPanel,
} from '../../../src/modules/access/ScopePages';
import { DatasourceManagementPage } from '../../../src/modules/access/ConfigurationPages';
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
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));

const user = { id: '1', username: 'member', displayName: '查阅专员' };
const owner = { id: '2', username: 'owner', displayName: '主审专员' };
const alternate = { id: '3', username: 'deputy', displayName: '替补专员' };
const source = { id: '8', name: '问卷库' };
const rule = { id: '9', name: '限制明细', content: '只返回汇总' };
const request = {
  id: '13',
  version: 4,
  requestId: '7',
  joint: true,
  source,
  rules: [rule],
  state: 'EFFECTIVE',
  grantee: user,
  approver: owner,
};
const second = { ...request, id: '14', source: { id: '10', name: '回访库' }, approver: alternate };
const department = {
  ...request,
  id: '15',
  departmentId: '17',
  departmentName: '督导组',
  state: 'ENDED',
  endedAt: '2026-12-11T10:00:00Z',
};
const binding = {
  id: '17',
  version: 5,
  name: department.departmentName,
  memberCount: 3,
  sources: [{ source, rules: [rule] }],
};
const page = (items: unknown[]) => ({ items, total: items.length, pageNum: 1, pageSize: 10 });

/** 目录只给出代表来源，联合详情、访问历史和审批配置各自独立读取。 */
function load() {
  const joint = vi.fn().mockResolvedValue(page([request, second]));
  const review = vi.fn().mockResolvedValue(preview);
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.includes('/grant-directory?'))
      return page([
        { id: '1', request },
        { id: '2', department },
      ]);
    if (path.includes('/grants?')) return joint();
    if (path.endsWith('-preview')) return review(options?.body);
    if (path.includes('/my-grants?')) return page([request]);
    if (path.includes('/my-department-grants?')) return page([department]);
    if (path === '/access/my-sources') return [];
    if (path === '/access/departments/17') return binding;
    if (path.includes('/responsibilities?'))
      return page([{ source, version: 6, state: 'READY', primary: owner, alternate }]);
    if (path.includes('/approver-options?')) return page([owner, alternate, user]);
    if (path.includes('/rule-options?')) return page([rule]);
    if (path.includes('/source-options?')) return page([source, second.source]);
    return page([]);
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '8' });
  return { joint, review };
}

it('联合详情重查失权时，清除上一批的批准记录和不可核实的撤销入口', async () => {
  const { joint } = load();
  const { cache } = renderRoutedPage(<GrantsPage />, '/iam/grants', [
    'grants.view',
    'grants.revoke',
  ]);
  fireEvent.click((await screen.findAllByRole('button', { name: '详情' }))[0]);
  const modal = within(await screen.findByRole('dialog'));
  await modal.findByText('回访库批准人');
  joint.mockRejectedValueOnce(new ApiError(403003, '已撤权'));
  await act(async () => {
    await cache.invalidateQueries({ queryKey: ['access', 'grant-joint-details'] });
  });
  await modal.findByText('当前无权查看这些内容');
  expect(modal.queryByText('回访库批准人')).toBeNull();
  expect(modal.queryByText('替补专员（deputy）')).toBeNull();
  expect(modal.queryByRole('button', { name: '撤销授权' })).toBeNull();
});
it('联合授权重读并显示全部范围，撤销预览失败保留原因，确认时只提交一次', async () => {
  const { joint, review } = load();
  joint.mockRejectedValueOnce(new ApiError(503001, '加载失败'));
  review.mockRejectedValueOnce(new ApiError(409001, '范围已更新'));
  renderRoutedPage(<GrantsPage />, '/iam/grants', ['grants.view', 'grants.revoke']);
  fireEvent.click((await screen.findAllByRole('button', { name: source.name }))[0]);
  await press('重新加载');
  await screen.findByText('回访库批准人');
  expect(screen.getAllByText(rule.content)).toHaveLength(2);
  await press('撤销授权');
  await screen.findByText('本次将结束同一申请的整组联合来源');
  fireEvent.change(screen.getByLabelText('撤销原因'), { target: { value: ' 项目结束 ' } });
  await press('核对影响');
  await screen.findByText('范围已更新');
  expect(mutation).not.toHaveBeenCalled();
  await press('核对影响');
  await press('确认撤销');
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(mutation).toHaveBeenCalledOnce();
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    '/access/grants/13/revoke',
    'POST',
    { expectedVersion: 4, reason: '项目结束', reviewToken: 'checked' },
    'grants.revoke',
  ]);
});

it('部门历史来源不提供个人撤销，经审计进入时可按原页返回', async () => {
  load();
  const { router } = renderRoutedPage(<GrantsPage />, '/iam/grants?auditReturn=%3FpageNum%3D4', [
    'grants.view',
    'grants.revoke',
    'departments.view',
    'audit.view',
  ]);
  fireEvent.click((await screen.findAllByRole('button', { name: '详情' }))[1]);
  const modal = within(await screen.findByRole('dialog'));
  expect(modal.getByRole('link', { name: '查看部门配置' })).toHaveAttribute(
    'href',
    '/iam/departments?department=17&tab=template',
  );
  expect(modal.queryByText('撤销授权')).toBeNull();
  fireEvent.click(modal.getByRole('button', { name: '关闭' }));
  await press('返回审计记录');
  await waitFor(() => expect(router.state.location.search).toBe('?pageNum=4'));
  expect(router.state.location.pathname).toBe('/iam/audit');
});

it('本人历史分开显示个人申请和已结束的部门来源，只读回看后返回当前范围', async () => {
  load();
  renderRoutedPage(<MyAccessPage />, '/my-access', [
    'my-access.view',
    'my-requests.view',
    'departments.view',
  ]);
  await press('历史来源');
  fireEvent.click(await screen.findByText(user.displayName));
  const personal = within(await screen.findByRole('dialog'));
  await personal.findByText('批准时规则');
  expect(personal.getByText(rule.name)).toBeInTheDocument();
  expect(personal.queryByText('撤销')).toBeNull();
  fireEvent.click(personal.getAllByRole('button', { name: '关闭' }).at(-1)!);
  fireEvent.click(screen.getByText('部门来源'));
  await screen.findByText(department.departmentName);
  await press(source.name);
  const modal = within(await screen.findByRole('dialog'));
  expect(await modal.findByText('结束时间')).toBeInTheDocument();
  expect(modal.getByRole('link', { name: department.departmentName })).toHaveAttribute(
    'href',
    '/iam/departments?department=17&tab=template',
  );
  fireEvent.click(modal.getAllByRole('button', { name: '关闭' }).at(-1)!);
  await press('返回当前访问范围');
  await screen.findByText('历史来源');
});

it('部门初始访问清空前后发生后台刷新，核对与提交继续使用原修订', async () => {
  const { review } = load();
  const { cache } = renderRoutedPage(<DepartmentAccessPanel id="17" />, '/iam/departments', [
    'departments.access',
    'departments.end-access',
  ]);
  await press('配置初始访问');
  await press('移除数据源');
  fireEvent.change(screen.getByLabelText('变更原因'), { target: { value: '授权到期' } });
  await press('核对');
  await screen.findByText('将结束该部门初始访问');
  await act(async () => {
    cache.setQueryData(['access', 'department', '17'], { ...binding, version: 6 });
  });
  await press('确认提交');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(review).toHaveBeenCalledWith({ sources: [], reason: '授权到期', expectedVersion: 5 });
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    '/access/departments/17',
    'PUT',
    { sources: [], reason: '授权到期', expectedVersion: 5, reviewToken: 'checked' },
    'departments.end-access',
  ]);
});

it('无结束权限时不能清空部门访问后以一般配置权限提交', async () => {
  load();
  renderRoutedPage(<DepartmentAccessPanel id="17" />, '/iam/departments', ['departments.access']);
  await press('配置初始访问');
  await press('移除数据源');
  await press('核对');
  await press('确认提交');
  await screen.findByText('没有结束初始访问的权限');
  expect(mutation).not.toHaveBeenCalled();
});

it('审批责任从详情进入，阻止两种职责由同一人承担，恢复后保留页签筛选', async () => {
  const { review } = load();
  const { router } = renderRoutedPage(
    <DatasourceManagementPage />,
    '/datasources?section=responsibilities&keyword=demo',
    ['sources.view', 'sources.approval-config'],
  );
  await press(source.name);
  await press('配置审批责任');
  const select = async (name: string) => {
    fireEvent.mouseDown(await screen.findByLabelText('选择替代负责人'));
    fireEvent.click((await screen.findAllByText(name)).at(-1)!);
  };
  await select('主审专员（owner）');
  await press('核对');
  await screen.findByText('请选择不同的替代负责人');
  expect(review).not.toHaveBeenCalled();
  await select('查阅专员（member）');
  await press('核对');
  await press('确认提交');
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    primaryUserId: '2',
    alternateUserId: '1',
    expectedVersion: 6,
    reviewToken: 'checked',
  });
  fireEvent.click(screen.getByText('数据源概况'));
  await waitFor(() => expect(router.state.location.search).toBe(''));
  fireEvent.click(screen.getByText('审批责任'));
  await waitFor(() => expect(router.state.location.search).toContain('keyword=demo'));
});

/** 非管理员只用当前范围做本地交集筛选，回看申请时仍需单独核权。 */
it('当前范围读取恢复后按规则与名称过滤，失权的原始申请不能显示明细', async () => {
  const scope = Array.from({ length: 12 }, (_, index) => ({
    source: { id: String(index), name: '值班站点-' + index },
    rules: [rule],
    origins: [{ id: '23', kind: 'REQUEST', originId: '7', originName: '申请 7', rules: [rule] }],
  }));
  const read = vi.fn().mockRejectedValueOnce(new ApiError(503001, '重试')).mockResolvedValue(scope);
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/access/my-sources') return read();
    throw new ApiError(403003, '原申请不可用');
  });
  const { router } = renderRoutedPage(<MyAccessPage />, '/my-access?ruleName=限制', [
    'my-requests.view',
    'my-requests.apply',
  ]);
  await press('重新加载');
  await screen.findByText('值班站点-0');
  fireEvent.click(screen.getByText('2'));
  await screen.findByText('值班站点-11');
  expect(router.state.location.search).toContain('pageNum=2');
  fireEvent.change(screen.getByLabelText('数据源名称'), { target: { value: ' 站点-8 ' } });
  await press('查询');
  await screen.findByText('值班站点-8');
  expect(router.state.location.search).not.toContain('pageNum=');
  expect(new URLSearchParams(router.state.location.search).get('sourceName')).toBe('站点-8');
  await press('查看详情');
  await press('查看申请');
  await screen.findByText('当前无权查看这些内容');
  expect(screen.queryByText('办理情况')).toBeNull();
  await press('关闭');
  await screen.findByText('申请 7');
  await press('关闭');
  await press('重置');
  await screen.findByText('值班站点-0');
  expect(router.state.location.search).not.toContain('ruleName');
  await press('申请额外数据访问');
  await waitFor(() => expect(router.state.location.pathname).toBe('/my-requests'));
  expect(router.state.location.search).toBe('?apply=new');
});

/** 变更来源时不能带出上一库的输出限制。 */
it('部门访问切换来源后清空原有规则，重选后核对影响和引用', async () => {
  const { review } = load();
  review.mockResolvedValue({
    ...preview,
    changes: [{ label: '数据源', after: second.source.name }],
    affected: [{ kind: '直属成员', count: 3 }],
    warnings: ['请复核范围'],
  });
  renderRoutedPage(<DepartmentAccessPanel id="17" />, '/iam/departments', ['departments.access']);
  await press('配置初始访问');
  fireEvent.mouseDown(await screen.findByLabelText('选择数据源'));
  fireEvent.click(await screen.findByText(second.source.name));
  await press('核对');
  await waitFor(() =>
    expect(screen.getByLabelText('选择输出限制规则')).toHaveAttribute('aria-invalid', 'true'),
  );
  expect(review).not.toHaveBeenCalled();
  fireEvent.mouseDown(screen.getByLabelText('选择输出限制规则'));
  fireEvent.click(await screen.findByText(rule.content));
  await press('核对');
  await screen.findByText('直属成员 3');
  expect(screen.getByText('请复核范围')).toBeInTheDocument();
  await press('确认提交');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    sources: [{ sourceId: '10', ruleIds: ['9'] }],
    expectedVersion: 5,
  });
});
