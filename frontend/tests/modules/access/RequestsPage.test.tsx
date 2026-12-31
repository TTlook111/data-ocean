import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useLocation } from 'react-router';
import { expect, it, vi } from 'vitest';
import { RequestsPage } from '../../../src/modules/access/RequestsPage';
import { GrantsPage } from '../../../src/modules/access/ScopePages';
import { api, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';

/**
 * 保留真实交互与提交逻辑，只替换读写接口。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 观察真实路由中的已应用条件，区分输入草稿和已经提交的筛选。
 */
function AppliedFilters() {
  return <output aria-label="已应用条件">{useLocation().search}</output>;
}

/**
 * 只统计审批列表和各分组计数，不计入数据源选项等独立请求。
 */
function approvalReads() {
  return vi.mocked(api).mock.calls.filter(([path]) => path.startsWith('/access/requests?'));
}

/**
 * 无效编号既不能改变已应用条件，也不能刷新列表或其他审批分组的计数。
 */
it('访问申请拦截错误编号，修正后按完整的长整数查询所有分组', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    // 原队列有一笔实际展示的单据，提交错误条件后应保持选中。
    const items =
      path.startsWith('/access/requests?requestId=53') && path.includes('queue=PENDING')
        ? [
            {
              id: '53',
              version: 1,
              applicant: { id: '2', displayName: '申请人甲', username: 'applicant' },
              purpose: '核对库存',
              items: [{ id: '1', state: 'PENDING', rules: [] }],
            },
          ]
        : [];
    return { items, total: items.length, pageNum: 1, pageSize: 10 };
  });
  renderPage(
    <>
      <RequestsPage />
      <AppliedFilters />
    </>,
    '/iam/access-requests?requestId=53&pageNum=2',
    ['access-requests.review', 'access-requests.route'],
  );
  const approval = await screen.findByRole('article', { name: '申请 53 的办理单据' });
  expect(approvalReads()).toHaveLength(3);
  const input = screen.getByLabelText('申请编号');
  const applied = screen.getByLabelText('已应用条件');
  for (const value of ['abc', '0', '-1', '1.5', '01', '9223372036854775808']) {
    // 非数字、非规范十进制和超出服务端长整数上限时均停留在原列表。
    fireEvent.change(input, { target: { value } });
    const submit = screen.getByRole('button', { name: '查询' });
    submit.focus();
    fireEvent.click(submit);
    await waitFor(() => expect(input).toHaveFocus());
    expect(input).toHaveAttribute('aria-invalid', 'true');
    expect(input).toHaveValue(value);
    expect(approval).toBeVisible();
    expect(applied.textContent).toBe('?requestId=53&pageNum=2');
    expect(approvalReads()).toHaveLength(3);
  }
  // 保留精确的十进制文本，不能经由 JavaScript Number 舍入。
  const maximum = '9223372036854775807';
  fireEvent.change(input, { target: { value: ' ' + maximum + ' ' } });
  fireEvent.submit(input.closest('form')!);
  await waitFor(() => expect(applied.textContent).toBe('?requestId=' + maximum));
  expect(input).not.toHaveAttribute('aria-invalid', 'true');
  await waitFor(() => expect(approvalReads()).toHaveLength(6));
  for (const [path] of approvalReads().slice(3)) {
    // 列表和两组计数必须使用相同的精确编号。
    expect(path).toContain('requestId=' + maximum);
  }
});

/**
 * 从旧链接进入时，隐藏条件也要能直接修正。非法编号不得触发查询或返回未过滤的记录。
 */
it.each([
  ['/iam/access-requests', '/access/requests?', 'access-requests.review'],
  ['/my-requests', '/access/my-requests?', 'my-requests.view'],
  ['/iam/grants', '/access/grant-directory?', 'grants.view'],
])('%s 直接打开非法申请编号时显示字段错误，重置后恢复查询', async (url, prefix, permission) => {
  const read = vi.mocked(api).mockResolvedValue({ items: [], total: 0, pageNum: 1, pageSize: 10 });
  renderPage(
    <>
      {url === '/iam/grants' ? <GrantsPage /> : <RequestsPage mine={url === '/my-requests'} />}
      <AppliedFilters />
    </>,
    url + '?requestId=abc',
    [permission],
  );
  const input = await screen.findByLabelText('申请编号');
  expect(input).toHaveValue('abc');
  // 展开隐藏筛选项和错误提示会分两次渲染，须等到用户确实能看到完整反馈。
  await waitFor(() => expect(screen.getByText('申请编号应为正整数')).toBeVisible());
  expect(screen.queryByText('正在加载单据')).toBeNull();
  expect(read.mock.calls.some(([path]) => path.startsWith(prefix))).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  await waitFor(() => expect(read.mock.calls.some(([path]) => path.startsWith(prefix))).toBe(true));
  expect(screen.getByLabelText('已应用条件').textContent).toBe('');
  await waitFor(() => expect(screen.queryByText('申请编号应为正整数')).toBeNull());
  expect(read.mock.calls.some(([path]) => path.includes('requestId=abc'))).toBe(false);
});

/**
 * 授权管理的普通入口支持按名称查找，不能把全部来源搜索都当作精确编号。
 */
it('授权管理重置申请编号后允许按来源名称查询', async () => {
  const read = vi.mocked(api).mockResolvedValue({ items: [], total: 0, pageNum: 1, pageSize: 10 });
  renderPage(<GrantsPage />, '/iam/grants?requestId=53', ['grants.view']);
  await screen.findByText('没有匹配的记录');
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  fireEvent.click(await screen.findByRole('button', { name: '更多筛选' }));
  const keyword = await screen.findByLabelText('来源名称或编号');
  fireEvent.change(keyword, { target: { value: '库存' } });
  fireEvent.submit(keyword.closest('form')!);
  await waitFor(() =>
    expect(read).toHaveBeenCalledWith(
      '/access/grant-directory?keyword=' + encodeURIComponent('库存'),
    ),
  );
});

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
