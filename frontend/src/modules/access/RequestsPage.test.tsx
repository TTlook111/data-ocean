import { fireEvent, screen, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { RequestsPage } from './RequestsPage';
import { api, mutation } from '../../shared/api';
import { renderPage } from '../../shared/test/renderPage';

/**
 * 保留真实交互与提交逻辑，只替换读写接口。
 */
vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 联合申请一项被驳回、另一项随之撤回，列表显示整单结论，详情逐项展示原结果。
 */
it('我的申请显示联合申请未通过，详情保留驳回和撤回', async () => {
  const request = {
    id: '53',
    purpose: '核对门店库存',
    applicant: { id: '1', displayName: '测试用户', username: 'fixture' },
    submittedAt: '2026-12-14T01:00:00Z',
    joint: true,
    items: [
      { id: '1', source: { name: '库存库' }, state: 'REJECTED', rules: [] },
      { id: '2', source: { name: '门店库' }, state: 'WITHDRAWN', rules: [] },
    ],
  };
  vi.mocked(api).mockImplementation(async (path) => {
    // 本人列表和详情读取相同子项，办理历史单独加载。
    if (path === '/access/requests/53') return request;
    if (path.endsWith('/history')) return [];
    return { items: [request], total: 1, pageNum: 1, pageSize: 10 };
  });
  renderPage(<RequestsPage mine />, '/my-requests', ['my-requests.view']);
  expect(await screen.findByText('联合申请未通过')).toBeVisible();
  expect(screen.queryByText('办理中')).toBeNull();

  // 核对状态各自所属的数据源，避免整单文案覆盖子项。
  fireEvent.click(screen.getByRole('button', { name: '查看详情' }));
  const detail = within(await screen.findByRole('dialog'));
  expect(await detail.findByRole('row', { name: /库存库.*已驳回/ })).toBeInTheDocument();
  expect(detail.getByRole('row', { name: /门店库.*已撤回/ })).toBeInTheDocument();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 独立办理、仍有下一步或已有授权的申请沿用各自状态，不能仅凭一项驳回判定整单。
 */
it.each([
  [false, ['REJECTED', 'WITHDRAWN'], '办理中'],
  [false, ['REJECTED', 'PENDING'], '办理中'],
  [true, ['REJECTED', 'WITHDRAWN', 'PENDING'], '办理中'],
  [true, ['REJECTED', 'WITHDRAWN', 'NEEDS_SUPPLEMENT'], '需补充'],
  [false, ['REJECTED', 'EFFECTIVE'], '部分已生效'],
  [true, ['WITHDRAWN', 'WITHDRAWN'], '已撤回'],
] as const)('我的申请联合生效为 %s，子项 %j 显示 %s', async (joint, states, expected) => {
  const items = states.map((state, index) => ({ id: String(index + 1), state }));
  vi.mocked(api).mockResolvedValue({
    items: [{ id: '53', purpose: '核对库存', joint, items, submittedAt: null }],
    total: 1,
    pageNum: 1,
    pageSize: 10,
  });
  renderPage(<RequestsPage mine />, '/my-requests', ['my-requests.view']);
  expect(await screen.findByText(expected)).toBeVisible();
  expect(screen.queryByText('联合申请未通过')).toBeNull();
});

/**
 * 同一表单从草稿核对返回后，正式提交也应使用最后一次核对的动作。
 */
it.each([true, false])('访问申请按核对动作显示确认按钮和结果，草稿为 %s', async (draft) => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.includes('/submission-preview')) {
      // 核对通过，不提前写入。
      return { affected: [], changes: [], warnings: [], reviewToken: 'review' };
    }
    return { items: [], total: 0, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockResolvedValue({});
  renderPage(<RequestsPage mine />, '/my-requests', ['my-requests.apply', 'my-requests.view']);
  fireEvent.click(await screen.findByRole('button', { name: '申请额外数据访问' }));
  const editor = within(await screen.findByRole('dialog'));
  fireEvent.change(editor.getByLabelText('业务用途'), { target: { value: '核对周报表' } });
  fireEvent.change(editor.getByLabelText('需要的数据'), { target: { value: '本周门店销量' } });
  fireEvent.click(editor.getByRole('button', { name: '保存草稿' }));
  await editor.findByText('核对申请数据访问');
  expect(editor.queryByText('确认提交')).toBeNull();
  if (!draft) {
    // 返回后切换为正式申请，不得继续沿用草稿。
    fireEvent.click(editor.getByText('返回修改'));
    fireEvent.click(editor.getByRole('button', { name: '核对' }));
    await editor.findByText('核对申请数据访问');
  }
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(editor.getByRole('button', { name: draft ? '保存草稿' : '确认提交' }));
  expect(await screen.findByText(draft ? '草稿已保存' : '访问申请已提交')).toBeVisible();
  expect(mutation).toHaveBeenCalledWith(
    '/access/my-requests',
    'POST',
    expect.objectContaining({ draft }),
    'my-requests.apply',
    expect.any(String),
  );
});
