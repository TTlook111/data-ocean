import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { GovernanceDiscoveryPanel } from '../../../src/modules/governance/GovernanceDiscoveryPanel';
import { GovernancePage } from '../../../src/modules/governance/GovernancePage';
// 只隔离网络边界，保留实际的表单、核对弹窗和失败恢复。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));

const path = '/governance/sources/7/objects/2/candidates';
const rights = [
  'governance.view',
  'governance.edit',
  'governance.confirm',
  'knowledge.view',
  'business-notes.view',
];
const row = {
  id: '13',
  version: 3,
  state: 'CANDIDATE',
  snapshotId: '2',
  basis: { structures: [], notes: [], foreignKey: false },
  definition: {
    name: '设备与维保',
    meaning: '设备对应维护记录',
    rule: '一对多',
    usage: '全部',
    pairs: [],
    relationWindow: { mode: 'NONE' },
  },
};
const other = { ...row, id: '14', definition: { ...row.definition, name: '站点和设备' } };
/** 发生中断时，按最新成功回执定位实际记录。 */
function candidates() {
  let records = [row, other];
  const read = vi.fn().mockImplementation(async () => ({
    items: records,
    total: records.length,
    pageSize: 12,
    pageNum: 1,
  }));
  const update = vi.fn().mockImplementation(async () => {
    records = [{ ...row, state: 'REJECTED', version: 4 }, other];
    return records[0];
  });
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url === path + '/13' && options?.method === 'PUT') return update(options.body);
    return read();
  });
  const view = renderRoutedPage(
    <GovernanceDiscoveryPanel kind="RELATION" canCreate path={path} source="7" />,
    '/governance/2?source=7',
    rights,
  );
  return {
    ...view,
    read,
    update,
    created: () => {
      records = [
        { ...row, id: '19', state: 'DRAFT', definition: { ...row.definition, name: '本次草稿' } },
        ...records,
      ];
      return { targetId: '19' };
    },
  };
}

it('人工新增关联丢失回执时沿用原命令，内容改变后重新核对并定位创建项', async () => {
  const { created } = candidates();
  vi.mocked(mutation)
    .mockRejectedValueOnce(new ApiError(503001, '暂不可用'))
    .mockResolvedValueOnce({})
    .mockImplementation(async () => created());
  await screen.findByDisplayValue(row.definition.name);
  await press('新增关联');
  await waitFor(() => expect(screen.getByLabelText('关联名称')).toHaveValue(''));
  const name = screen.getByLabelText('关联名称');
  fireEvent.change(name, { target: { value: '试填关联' } });
  await press('保存草稿');
  await screen.findByRole('alert');
  await press('保存草稿');
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(2));
  await waitFor(() => expect(screen.getByRole('button', { name: '保存草稿' })).toBeEnabled());
  fireEvent.change(name, { target: { value: '本次草稿' } });
  await press('保存草稿');
  await screen.findByRole('heading', { name: '本次草稿' });
  const [first, retry, last] = vi.mocked(mutation).mock.calls;
  expect(first[4]).toBe(retry[4]);
  expect(last[4]).not.toBe(first[4]);
  expect(last[2]).toMatchObject({ name: '本次草稿', action: 'SAVE' });
  expect(last[0]).toBe(path + '?kind=RELATION');
});

it('切换候选、浏览器离开均需处理未保存输入，拒绝按原编号和修订发出', async () => {
  const { router, update } = candidates();
  fireEvent.change(await screen.findByLabelText('关联名称'), { target: { value: '草稿修改' } });
  const unload = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(unload);
  expect(unload.defaultPrevented).toBe(true);
  await press(other.definition.name);
  await press('继续编辑');
  expect(screen.getByLabelText('关联名称')).toHaveValue('草稿修改');
  await act(async () => {
    await router.navigate('/governance');
  });
  await press('继续编辑');
  expect(router.state.location.pathname).toBe('/governance/2');
  await press(other.definition.name);
  await press('放弃修改');
  await screen.findByDisplayValue(other.definition.name);
  await press(row.definition.name);
  await screen.findByDisplayValue(row.definition.name);
  await press('拒绝关联');
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(dialog.getByRole('button', { name: '拒绝关联' }));
  await screen.findByText('已拒绝');
  expect(update).toHaveBeenCalledWith(expect.objectContaining({ action: 'REJECT', version: 3 }));
  expect(mutation).not.toHaveBeenCalled();
});

/** 重复的变更来源指向同一字段时只提供一个入口，保留原列表筛选和页码。 */
it('工作台从同源影响进入目标字段，返回后恢复列表焦点', async () => {
  const target = { kind: 'COLUMN', objectId: '2', targetId: '33' };
  const change = { impactId: '6', target, targetName: 'station_code' };
  const object = {
    sourceId: '7',
    objectId: '2',
    observationId: '42',
    qualifiedName: 'service.events',
    businessName: '巡检事件',
    pendingKinds: ['TABLE', 'COLUMN'],
    pendingImpacts: [change, { ...change, impactId: '7' }],
    progress: 'IN_PROGRESS',
    totalCount: 2,
    confirmedCount: 1,
    availability: 'AVAILABLE',
  };
  const table = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '读取中断'))
    .mockResolvedValue({
      currentSnapshotId: '4',
      page: { items: [object], pageSize: 10, pageNum: 2, total: 17 },
    });
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/datasources/options?'))
      return [{ id: '7', name: '运维', lifecycle: 'ENABLED' }];
    if (url.includes('/objects?')) return table();
    return { items: [], pageNum: 1, pageSize: 10, total: 0 };
  });
  const { router } = renderRoutedPage(
    <GovernancePage />,
    '/governance?source=7&keyword=events&pageNum=2',
    rights,
  );
  await press('重新加载');
  await press('station_code');
  await waitFor(() => expect(router.state.location.pathname).toBe('/governance/2'));
  expect(router.state.location.search).toContain('entry=33');
  expect(router.state.location.state.listSearch).toContain('keyword=events');
  expect(router.state.location.state.listSearch).toContain('pageNum=2');
  await act(async () => {
    await router.navigate('/governance?source=7&keyword=events&pageNum=2', {
      state: { returnObject: '2' },
    });
  });
  await waitFor(() => expect(screen.getByRole('button', { name: '治理' })).toHaveFocus());
  await press('治理');
  await waitFor(() => expect(router.state.location.pathname).toBe('/governance/2'));
  expect(router.state.location.search).not.toContain('entry=');
  await press('业务说明');
  await waitFor(() => expect(router.state.location.pathname).toBe('/business-notes'));
  expect(router.state.location.search).toBe('?source=7');
});

/** 过滤仅在同源内应用。错误回读时不可改用第一个数据源。 */
it('选项重试后保留指定来源，查询与翻页沿用来源，重置不带旧筛选', async () => {
  const options = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '读取失败'))
    .mockResolvedValue([
      { id: '9', name: '其他源', lifecycle: 'ENABLED' },
      { id: '7', name: '样本源', lifecycle: 'ENABLED' },
    ]);
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.includes('/options?')) return options();
    if (url.includes('/objects?'))
      return {
        currentSnapshotId: '4',
        page: {
          items: [
            {
              sourceId: '7',
              objectId: '2',
              observationId: '42',
              qualifiedName: 'inspection.records',
              pendingKinds: [],
              pendingImpacts: [],
              totalCount: 3,
              confirmedCount: 1,
              availability: 'AVAILABLE',
            },
          ],
          pageSize: 10,
          pageNum: 1,
          total: 18,
        },
      };
    return { items: [], pageSize: 10, pageNum: 1, total: 0 };
  });
  const { router } = renderRoutedPage(<GovernancePage />, '/governance?source=7', rights);
  await press('重新加载');
  await screen.findByText('inspection.records');
  const input = screen.getByLabelText('表名、业务名称或原注释');
  fireEvent.change(input, { target: { value: 'records' } });
  await press('查询');
  await waitFor(() => expect(router.state.location.search).toContain('keyword=records'));
  fireEvent.click(await screen.findByText('2'));
  await waitFor(() => expect(router.state.location.search).toContain('pageNum=2'));
  expect(router.state.location.search).toContain('source=7');
  await press('重置');
  await waitFor(() => expect(input).toHaveValue(''));
  expect(router.state.location.search).not.toContain('keyword');
  await press('知识文档');
  await waitFor(() => expect(router.state.location.search).toBe('?source=7'));
  expect(vi.mocked(api).mock.calls.some(([path]) => path.includes('/sources/9/'))).toBe(false);
});
