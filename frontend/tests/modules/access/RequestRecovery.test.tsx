import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { RequestsPage, RequestDrawer } from '../../../src/modules/access/RequestsPage';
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

const assignee = { id: '1', displayName: '审核专员', username: 'handler' };
const applicant = { id: '9', displayName: '申请专员', username: 'applicant' };
const source = { id: '12', name: '维护库' };
const rule = { id: '20', name: '汇总规则', content: '仅允许汇总' };
const item = { id: '23', source, rules: [rule], state: 'PENDING', assignee };
const request = {
  id: '61',
  version: 8,
  purpose: '核对维保频率',
  applicant,
  items: [item],
  dataNeeded: '维保次数',
  planAvailable: true,
  planSources: [source],
  joint: false,
};
const own = { ...request, applicant: assignee, items: [{ ...item, state: 'DRAFT' }] };
const rights = [
  'access-requests.route',
  'access-requests.review',
  'access-requests.reject',
  'sources.approval-config',
  'grants.view',
];
const page = (items: unknown[]) => ({ items, pageNum: 1, pageSize: 10, total: items.length });

/** 已办理和待分流取自不同队列。只有实际提交后才展示对应查看入口。 */
function load(row = request) {
  const read = vi.fn().mockResolvedValue(row);
  const verify = vi.fn().mockResolvedValue({
    ...preview,
    changes: [{ field: 'assignee', label: '当前负责人', after: '新负责人' }],
  });
  const responsibilities = vi
    .fn()
    .mockResolvedValue(page([{ source, version: 3, primary: assignee, alternate: applicant }]));
  const handled = { ...request, items: [{ ...item, state: 'EFFECTIVE', handler: assignee }] };
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.includes('preview')) return verify(options?.body);
    if (path.endsWith('/handled')) return handled;
    if (path === '/access/requests/61') return read();
    if (path.includes('/my-requests?')) return page([row]);
    if (path.includes('/responsibilities?')) return responsibilities();
    if (path.includes('approver-options')) return page([applicant, assignee]);
    if (path.includes('source-options')) return page([source]);
    if (path.includes('rule-options')) return page([rule]);
    if (path.includes('queue=HANDLED')) return page([handled]);
    if (path.includes('queue=ROUTING'))
      return page([{ ...row, items: [{ ...item, state: 'ROUTING', assignee: null }] }]);
    if (path.includes('/requests?'))
      return page([{ ...row, id: '60', purpose: '另一份申请' }, row]);
    return [];
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '61' });
  return { read, verify, responsibilities };
}
const fill = (name: string, value: string) =>
  fireEvent.change(screen.getByLabelText(name), { target: { value } });
/** 切换审批组后必须丢弃原选中项。审批读取使用经办记录，不读取本人的申请接口。 */
it('指定收件项批准必须选择规则，核对失败后可重试并回看本次授权', async () => {
  const { verify } = load();
  verify.mockRejectedValueOnce(new ApiError(409001, '规则有变动')).mockResolvedValue({
    ...preview,
    changes: [{ field: 'rule', label: rule.name, after: rule.content }],
  });
  const { router } = renderRoutedPage(
    <RequestsPage />,
    '/iam/access-requests?queue=HANDLED&pageNum=3&selected=61&state=ENDED',
    rights,
  );
  fireEvent.click(await screen.findByText(/待我审批/));
  await waitFor(() => expect(router.state.location.search).toBe('?queue=PENDING'));
  fireEvent.click(await screen.findByText(request.purpose));
  await screen.findByRole('article', { name: '申请 61 的办理单据' });
  await press('核定并批准');
  await press('核对');
  await screen.findByText('请选择至少一条输出限制规则');
  expect(verify).not.toHaveBeenCalled();
  fireEvent.mouseDown(screen.getByLabelText('选择输出限制规则'));
  fireEvent.click(await screen.findByText(rule.content));
  await press('核对');
  await screen.findByText('规则有变动');
  await press('核对');
  await press('确认提交');
  await press('查看结果');
  const modal = within(await screen.findByRole('dialog'));
  expect(await modal.findByRole('link', { name: '查看授权来源' })).toHaveAttribute(
    'href',
    '/iam/grants?requestId=61',
  );
  expect(modal.queryByText('核定并批准')).toBeNull();
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    ruleIds: ['20'],
    action: 'APPROVE',
    itemId: '23',
    expectedVersion: 8,
    reviewToken: 'checked',
  });
});

it('分流时责任读取中断可重试，返回单据核对实际负责人后分派', async () => {
  const { responsibilities } = load();
  responsibilities.mockRejectedValueOnce(new ApiError(503001, '重读'));
  renderRoutedPage(<RequestsPage />, '/iam/access-requests?queue=ROUTING', rights);
  await press('配置审批责任');
  await press('重新加载');
  await screen.findByLabelText('选择主审批人');
  await press('取消');
  await press('核定数据源');
  fireEvent.mouseDown(await screen.findByLabelText('选择数据源'));
  fireEvent.click((await screen.findAllByText(source.name)).at(-1)!);
  await screen.findByText('审批负责人 · 新负责人');
  await press('核对');
  await press('确认提交');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    action: 'ROUTE',
    sourceId: '12',
    itemId: '23',
    expectedVersion: 8,
  });
  expect(screen.queryByText('查看结果')).toBeNull();
});

it('联合办理变更必须附带原因，核对后后台刷新不能改变确认版本', async () => {
  load();
  const { cache } = renderRoutedPage(
    <RequestDrawer id="61" close={vi.fn()} />,
    '/iam/access-requests',
    rights,
  );
  await press('拆分与联合设置');
  fireEvent.click(await screen.findByRole('switch', { name: '联合生效' }));
  fill('办理说明', '联合核定');
  await press('核对');
  await screen.findByRole('button', { name: '确认提交' });
  await act(async () => {
    cache.setQueryData(['access', 'request', '61', false], { ...request, version: 9 });
  });
  await press('确认提交');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    action: 'PLAN',
    joint: true,
    expectedVersion: 8,
    sourceIds: ['12'],
    reason: '联合核定',
  });
});

it('审批详情撤权时收回历史标题、办理窗口和未提交动作', async () => {
  const { read } = load();
  const { cache } = renderRoutedPage(
    <RequestDrawer id="61" close={vi.fn()} />,
    '/iam/access-requests',
    rights,
  );
  await press('驳回');
  await screen.findByLabelText('办理说明');
  read.mockRejectedValueOnce(new ApiError(403003, '权限已收回'));
  await act(async () => {
    await cache.invalidateQueries({ queryKey: ['access', 'request', '61'] });
  });
  await screen.findByText('当前无权查看这些内容');
  expect(screen.queryAllByText(request.purpose)).toHaveLength(0);
  expect(screen.queryByLabelText('办理说明')).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});

it('本人草稿核对后刷新仍提交原始版本，冲突时保留输入', async () => {
  load(own);
  vi.mocked(mutation).mockRejectedValueOnce(new ApiError(409001, '单据已变化'));
  const { cache } = renderRoutedPage(<RequestsPage mine />, '/my-requests', [
    'my-requests.view',
    'my-requests.apply',
  ]);
  await press(own.purpose);
  await press('编辑');
  await screen.findByLabelText('业务用途');
  fill('业务用途', '核对月度维保频率');
  await press('核对');
  await screen.findByRole('button', { name: '确认提交' });
  await act(async () => {
    cache.setQueryData(['access', 'request', '61', false], { ...own, version: 9 });
  });
  await press('确认提交');
  await screen.findByText('单据已变化');
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    expectedVersion: 8,
    purpose: '核对月度维保频率',
    sourceIds: ['12'],
  });
  await press('返回修改');
  expect(screen.getByLabelText('业务用途')).toHaveValue('核对月度维保频率');
});

it('从快捷申请返回后不重开，删除草稿成功后回到原筛选', async () => {
  load(own);
  const { router } = renderRoutedPage(
    <RequestsPage mine />,
    '/my-requests?apply=new&keyword=demo',
    ['my-requests.view', 'my-requests.apply', 'my-requests.withdraw'],
  );
  await press('取消');
  await waitFor(() => expect(router.state.location.search).toBe('?keyword=demo'));
  await press(own.purpose);
  await press('删除草稿');
  await screen.findByText('删除后将从草稿中移除。');
  await press('核对');
  await press('确认提交');
  await waitFor(() => expect(router.state.location.search).toBe('?keyword=demo'));
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    action: 'WITHDRAW',
    itemId: '23',
    expectedVersion: 8,
  });
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
});
