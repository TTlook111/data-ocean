import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { DepartmentAction, DepartmentEditor } from '../../../src/modules/iam/DepartmentDialogs';
import type { Department } from '../../../src/modules/iam/types';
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

/** 构造来源、后代和可选目的地，保留版本供写入核对。 */
function department(id: string, name: string, children: Department[] = []): Department {
  return {
    id,
    name,
    code: 'D' + id,
    version: 3,
    lifecycle: 'ENABLED',
    parent: null,
    note: null,
    manager: null,
    children,
    sortOrder: 1,
    directMemberCount: 2,
    descendantMemberCount: 0,
    totalMemberCount: 2,
    accessReviewRequired: false,
  };
}
const child = department('11', '来源下级');
const origin = department('1', '原部门', [child]);
const target = department('2', '接收部门');
const tree = [origin, target];

/**
 * 选择当前子树以外的部门，禁用目标不应进入选项。
 */
async function chooseTarget() {
  const select = await screen.findByRole('combobox', { name: '目标部门' });
  fireEvent.mouseDown(select);
  const option = (await screen.findAllByText('接收部门')).find((node) =>
    node.closest('.ant-select-item-option'),
  )!;
  expect(screen.queryByText('来源下级')).toBeNull();
  fireEvent.click(option);
  fireEvent.change(screen.getByLabelText('操作原因'), { target: { value: '  组织调整  ' } });
  fireEvent.click(screen.getByRole('button', { name: '核对影响' }));
}

it.each(['中途空页', '成员重复', '总数改变', '正常分页'])(
  '整批迁移只接受完整且唯一的成员集合 %s',
  async (mode) => {
    let reads = 0;
    const first = { id: 'A', version: 5 };
    const next = { id: 'B', version: 7 };
    const close = vi.fn();
    vi.mocked(api).mockImplementation(async (path) => {
      if (!path.includes('/members?')) return preview;
      const pageNum = ++reads;
      // 额外请求立刻报告，避免测试本身无限等待。
      if (pageNum > 2) throw new Error('不应继续翻页');
      const items =
        pageNum === 1 ? [first] : mode === '中途空页' ? [] : mode === '成员重复' ? [first] : [next];
      return { items, total: pageNum === 2 && mode === '总数改变' ? 1 : 2, pageNum, pageSize: 100 };
    });
    vi.mocked(mutation).mockResolvedValue({ targetId: '1' });
    renderPage(
      <DepartmentAction department={origin} action="member-transfers" tree={tree} close={close} />,
      '/iam/departments',
      ['departments.transfer-members'],
    );
    await chooseTarget();
    if (mode !== '正常分页') {
      await waitFor(() => expect(screen.getByText(/成员列表已变化/)).toBeVisible());
      expect(reads).toBe(2);
      expect(screen.getByLabelText('操作原因')).toHaveValue('  组织调整  ');
      expect(vi.mocked(api).mock.calls.some(([path]) => path.endsWith('impact-preview'))).toBe(
        false,
      );
      return;
    }
    fireEvent.click(await screen.findByRole('button', { name: '确认迁移全部直属成员' }));
    await waitFor(() => expect(close).toHaveBeenCalled());
    expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
      expectedVersion: 3,
      reason: '组织调整',
      members: [
        { userId: 'A', version: 5 },
        { userId: 'B', version: 7 },
      ],
      destination: { id: '2', version: 3 },
    });
  },
);

it('迁移子部门排除已归档的下级，保留原有的修订号', async () => {
  vi.mocked(api).mockResolvedValue(preview);
  const root = {
    ...origin,
    children: [child, { ...department('12', '历史部门'), lifecycle: 'ARCHIVED' }],
  };
  renderPage(
    <DepartmentAction
      department={root}
      action="child-transfers"
      tree={[root, target]}
      close={vi.fn()}
    />,
    '/iam/departments',
    ['departments.transfer-members'],
  );
  await chooseTarget();
  await screen.findByRole('button', { name: '确认迁移全部直属子部门' });
  expect(vi.mocked(api).mock.calls[0][1]?.body).toMatchObject({
    action: 'MOVE_CHILDREN',
    proposal: { children: [{ id: '11', version: 3 }] },
  });
});

it('部门恢复必须复核成员，失败后仍可重新核对', async () => {
  vi.mocked(api)
    .mockRejectedValueOnce(new ApiError(409001, '部门有变化'))
    .mockResolvedValue(preview);
  renderPage(
    <DepartmentAction
      department={{ ...origin, lifecycle: 'DISABLED' }}
      action="enable"
      tree={tree}
      close={vi.fn()}
    />,
    '/iam/departments',
    ['departments.enable'],
  );
  const modal = within(await screen.findByRole('dialog'));
  fireEvent.change(modal.getByLabelText('恢复原因'), { target: { value: '恢复组织' } });
  const next = modal.getByRole('button', { name: '核对影响' });
  fireEvent.click(next);
  await modal.findByText('请先完成复核');
  expect(api).not.toHaveBeenCalled();
  fireEvent.click(modal.getByRole('checkbox'));
  fireEvent.click(next);
  await modal.findByRole('alert');
  fireEvent.click(next);
  await screen.findByRole('button', { name: '确认复核并恢复部门' });
  expect(vi.mocked(api).mock.calls.at(-1)?.[1]?.body).toMatchObject({
    action: 'ENABLE',
    proposal: { reviewedMembers: true },
  });
});

it('新增部门提交时保留编号和上级，核对成功按回执定位', async () => {
  const created = vi.fn();
  vi.mocked(api).mockImplementation(async (path) => (path.includes('user-options') ? [] : preview));
  vi.mocked(mutation).mockResolvedValue({ targetId: '51' });
  renderPage(
    <DepartmentEditor
      department={null}
      parentId="2"
      tree={tree}
      close={vi.fn()}
      created={created}
    />,
    '/iam/departments',
    ['departments.create'],
  );
  fireEvent.change(await screen.findByLabelText('部门名称'), { target: { value: '巡检部' } });
  fireEvent.change(screen.getByLabelText('部门编号'), { target: { value: 'OBS' } });
  fireEvent.click(screen.getByRole('button', { name: '核对并保存' }));
  fireEvent.click(await screen.findByRole('button', { name: '确认保存' }));
  await waitFor(() => expect(created).toHaveBeenCalledWith('51'));
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    code: 'OBS',
    name: '巡检部',
    parentId: '2',
  });
});
