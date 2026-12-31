import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { DatasourcePage } from '../../../src/modules/datasource/DatasourcePage';
// jsdom 没有浏览器的滚动定位，保留分项检查区域与真实表单。
Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', {
  configurable: true,
  value: vi.fn(),
});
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
const source = {
  id: '25',
  version: 4,
  name: '监测库',
  databaseType: 'MYSQL',
  lifecycle: 'ENABLED',
};
const successful = {
  checkId: 'c2',
  canEnable: true,
  items: [{ code: 'BUSINESS_READ', label: '只读安全', status: 'PASS' }],
  businessReadStatus: 'UNKNOWN',
  availableSchemas: [],
  verifiedSchemas: [],
};
const failed = {
  ...successful,
  checkId: 'c1',
  canEnable: false,
  items: [{ code: 'CONNECTION', label: '网络连通性', status: 'FAIL', message: '网络不可达' }],
};
const click = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));
const change = (label: string, value: string) =>
  fireEvent.change(screen.getByLabelText(label), { target: { value } });

/** 使用服务端分项检查状态，复核与正式提交分别记录。 */
function setup(permissions: string[], lifecycle = 'ENABLED') {
  const check = vi.fn().mockResolvedValue(successful);
  const review = vi.fn().mockResolvedValue(preview);
  const row = { ...source, lifecycle };
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.endsWith('/connection-checks')) return check(options?.body);
    if (path.endsWith('/impact-preview')) return review(options?.body);
    if (path.includes('/credential-changes/by-command/'))
      return { state: 'FAILED', message: '原连接仍在使用' };
    if (path === '/datasources/25')
      return {
        source: row,
        credentialConfigured: true,
        configuration: {
          name: source.name,
          databaseType: 'MYSQL',
          host: 'db.test',
          account: 'mon',
          databaseName: 'sample',
          port: 3306,
          schemas: [],
        },
        schedule: { state: 'SCHEDULED', paused: false },
      };
    return { items: [row], pageNum: 1, pageSize: 10, total: 17 };
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: source.id });
  renderPage(<DatasourcePage />, '/datasources', ['sources.view', ...permissions]);
  return { check, review };
}

/** 失败的连接不能用作恢复依据，检查重试后仅提交最新通过的编号。 */
it('恢复时展示失败检查项，重试通过后保留原因并重新核对', async () => {
  const { check, review } = setup(['sources.enable', 'sources.test'], 'DISABLED');
  check.mockResolvedValueOnce(failed);
  review.mockRejectedValueOnce(new ApiError(409001, '请重新核对'));
  fireEvent.click(await screen.findByText(source.name));
  await click('恢复数据源');
  expect(screen.getByRole('region', { name: '操作对象' })).toHaveTextContent('监测库');
  await click('测试当前连接');
  expect(await screen.findByText('网络连通性')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '核对影响' })).toBeDisabled();
  await click('测试当前连接');
  await screen.findByText('当前连接和必要读取检查通过');
  change('操作原因', '维护完毕');
  await click('核对影响');
  await screen.findByText('请重新核对');
  expect(mutation).not.toHaveBeenCalled();
  await click('核对影响');
  await click('确认恢复数据源');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    '/datasources/25/lifecycle',
    'POST',
    {
      action: 'RESTORE_SOURCE',
      expectedVersion: 4,
      proposal: { reason: '维护完毕', checkId: 'c2' },
      reviewToken: 'checked',
    },
    'sources.enable',
  ]);
});

/** 搜索、翻页后进入维护操作，保留当前版本和暂停原因。 */
it('暂停定时要先填写说明，核对使用当前连接修订', async () => {
  const { review } = setup(['sources.pause']);
  // 正式接口返回来源详情，不能用只有命令核实时才出现的 targetId 代替。
  const detail = {
    source: { ...source, version: source.version + 1 },
    schedule: { state: 'PAUSED', paused: true },
  };
  vi.mocked(mutation).mockResolvedValueOnce(detail);
  await screen.findByText(source.name);
  change('数据源名称', '监测');
  await click('查询');
  await waitFor(() =>
    expect(
      vi.mocked(api).mock.calls.some(([path]) => decodeURIComponent(path).includes('name=监测')),
    ).toBe(true),
  );
  await click('重置');
  await waitFor(() => expect(screen.getByLabelText('数据源名称')).toHaveValue(''));
  fireEvent.click(await screen.findByText('2'));
  await waitFor(() =>
    expect(vi.mocked(api).mock.calls.some(([path]) => path.includes('pageNum=2'))).toBe(true),
  );
  fireEvent.click(await screen.findByText(source.name));
  await click('暂停定时');
  expect(screen.getByRole('button', { name: '核对' })).toBeDisabled();
  change('原因', '维护窗口');
  await click('核对');
  await click('确认暂停');
  expect(review).toHaveBeenCalledWith({
    action: 'PAUSE_SCHEDULE',
    expectedVersion: 4,
    proposal: { reason: '维护窗口' },
  });
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0][0]).toBe('/datasources/25/schedule/state');
  // 成功后核对窗关闭，不能提示失败并让用户再次提交。
  await waitFor(() => expect(screen.queryByRole('button', { name: '确认暂停' })).toBeNull());
  expect(screen.queryByText('操作已提交，暂时无法定位记录')).toBeNull();
});

/** 凭据更换的预览不携带明文，提交后只通过原命令读取回执。 */
it('更改密码使旧探测失效，切换失败后返回回执且不重提', async () => {
  const { check, review } = setup(['sources.edit']);
  check.mockResolvedValueOnce(failed);
  fireEvent.click(await screen.findByText(source.name));
  await click('更换凭据');
  await screen.findByLabelText('数据库密码');
  change('数据库密码', 'first-test');
  await click('测试新凭据');
  await screen.findByText('网络不可达');
  expect(screen.getByRole('button', { name: '核对更换' })).toBeDisabled();
  await click('重新测试');
  await screen.findByText('新凭据测试通过');
  change('数据库密码', 'second-test');
  expect(screen.getByRole('button', { name: '核对更换' })).toBeDisabled();
  await click('测试新凭据');
  await screen.findByText('新凭据测试通过');
  await click('核对更换');
  await click('确认更换');
  await screen.findByText('原连接仍在使用');
  expect(screen.queryByLabelText('数据库密码')).toBeNull();
  expect(review).toHaveBeenCalledWith({
    action: 'REPLACE_CREDENTIAL',
    expectedVersion: 4,
    proposal: { account: 'mon', credentialProvided: true, checkId: 'c2' },
  });
  expect(mutation).toHaveBeenCalledOnce();
  const [path, , body, , command] = vi.mocked(mutation).mock.calls[0];
  expect(body).toMatchObject({ password: 'second-test' });
  expect(vi.mocked(api).mock.calls.map(([p]) => p)).toContain(path + '/by-command/' + command);
});

/** 保存前编辑主机必须重测。正式提交后才可以进入目录。 */
it('新连接补全必填字段、换地址重测后核对并启用', async () => {
  const { check, review } = setup([
    'sources.create',
    'sources.test',
    'sources.enable',
    'catalog.view',
  ]);
  check.mockRejectedValueOnce(new ApiError(409001, '连接已变动'));
  await click('新增数据源');
  const modal = within(await screen.findByRole('dialog'));
  await click('测试连接');
  expect(await modal.findByText('请输入连接地址')).toBeInTheDocument();
  expect(check).not.toHaveBeenCalled();
  for (const label of ['数据源名称', '连接地址', '数据库', '数据库只读账号', '数据库密码']) {
    fireEvent.change(modal.getByLabelText(label), { target: { value: 'synthetic' } });
  }
  await click('测试连接');
  await modal.findByText('连接已变动');
  await click('测试连接');
  await modal.findByText('已核对专用只读权限');
  fireEvent.change(modal.getByLabelText('连接地址'), { target: { value: 'replica.test' } });
  expect(modal.getByRole('button', { name: '核对并启用' })).toBeDisabled();
  await click('测试连接');
  await modal.findByText('已核对专用只读权限');
  await click('核对并启用');
  await click('确认启用');
  expect(review.mock.calls[0][0]).toMatchObject({
    proposal: {
      configuration: { host: 'replica.test' },
      targetLifecycle: 'ENABLED',
      checkId: 'c2',
    },
  });
  expect(review.mock.calls[0][0]).not.toHaveProperty('password');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
});

/** 已有草稿的启用协议只提交检查号。不得静默丢弃尚未保存的连接修改。 */
it('测试通过后修改草稿名称需先保存，不能拿旧配置启用', async () => {
  const { review } = setup(['sources.edit', 'sources.enable', 'sources.test'], 'DRAFT');
  fireEvent.click(await screen.findByText(source.name));
  await click('编辑连接');
  await click('测试连接');
  await screen.findByText('已核对专用只读权限');
  fireEvent.change(screen.getByDisplayValue(source.name), { target: { value: '新名称' } });
  await click('核对并启用');
  await screen.findByText('请先保存连接修改，再测试并启用');
  expect(review).not.toHaveBeenCalled();
  await click('核对并保存');
  await click('确认保存');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  const [path, method, body] = vi.mocked(mutation).mock.calls[0];
  expect([path, method]).toEqual(['/datasources/25/configuration', 'PUT']);
  expect(body).toMatchObject({ configuration: { name: '新名称' }, expectedVersion: 4 });
});

it('已停用来源只有恢复流程，编辑连接不能套用草稿启用', async () => {
  setup(['sources.edit', 'sources.enable', 'sources.test'], 'DISABLED');
  fireEvent.click(await screen.findByText(source.name));
  await screen.findByText('恢复数据源');
  await click('编辑连接');
  await screen.findByText('测试连接');
  expect(screen.queryByText('核对并启用')).toBeNull();
});

it('未改动的草稿按已保存修订测试和启用，不重交连接配置', async () => {
  setup(['sources.edit', 'sources.enable', 'sources.test'], 'DRAFT');
  fireEvent.click(await screen.findByText(source.name));
  await click('编辑连接');
  await click('测试连接');
  await screen.findByText('已核对专用只读权限');
  await click('核对并启用');
  await click('确认启用');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    '/datasources/25/enable',
    'POST',
    { expectedVersion: 4, checkId: 'c2', reviewToken: 'checked' },
    'sources.enable',
  ]);
});

/** 危险动作先展示当前对象与具体后果，取消不核对也不提交。 */
it.each([
  ['ENABLED', 'sources.disable', '停用数据源', '停用后将阻止新的访问和采集。'],
  [
    'DISABLED',
    'sources.retire',
    '退役数据源',
    '退役将删除此数据源的连接凭据，保留历史目录和配置记录。',
  ],
])('办理%s来源前可看清危险操作的实际后果', async (state, right, title, warning) => {
  const { review } = setup([right], state);
  fireEvent.click(await screen.findByText(source.name));
  await click(title);
  const summary = await screen.findByRole('region', { name: '操作对象' });
  expect(summary).toHaveTextContent(source.name);
  expect(summary).toHaveTextContent(warning);
  await click('取消');
  await waitFor(() => expect(screen.queryByText(warning)).toBeNull());
  expect(review).not.toHaveBeenCalled();
  expect(mutation).not.toHaveBeenCalled();
});
