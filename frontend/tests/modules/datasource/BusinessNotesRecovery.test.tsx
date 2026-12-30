import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { Route, Routes } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderPage, renderRoutedPage } from '../../helpers/renderPage';
import { BusinessNotesPage } from '../../../src/modules/datasource/BusinessNotesPage';

// 使用真实数据源选择和详情路由，只隔离网络。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 详情按原编号回读，列表和来源选择拥有各自的接口返回。
 */
function openNote(detail: () => Promise<unknown>, edit = false) {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/datasources/options?'))
      return [{ id: '7', name: '样本库', lifecycle: 'ENABLED' }];
    if (path === '/business-notes/18') return detail();
    return { items: [], total: 0, pageNum: 1, pageSize: 10 };
  });
  renderPage(
    <BusinessNotesPage />,
    '/business-notes?source=7&' + (edit ? 'edit' : 'detail') + '=18',
    ['business-notes.view', 'business-notes.replace'],
  );
}

const record = {
  note: {
    id: '18',
    sourceId: '7',
    sourceName: '样本库',
    revision: 3,
    state: 'WITHDRAWN',
    referenceCount: 2,
  },
  content: {
    title: '检验条件',
    revision: 3,
    body: '核对采样日期',
    attachments: [{ id: '11', name: '原始说明.pdf' }],
  },
  revisions: [3, 2],
  withdrawalReason: '标准更新',
};

it.each([false, true])('详情或编辑入口拒绝其他来源的正文与附件，编辑模式 %s', async (edit) => {
  openNote(async () => ({ ...record, note: { ...record.note, sourceId: '9' } }), edit);
  // 详情挂在独立浮层中，先等待浮层开放，再验证告警与内容隔离。
  const scope = edit ? screen : within(await screen.findByRole('dialog', {}, { timeout: 5000 }));
  await waitFor(() => expect(scope.getByText('该业务说明不属于当前数据源')).toBeVisible(), {
    timeout: 5000,
  });
  expect(screen.queryByText(record.content.title)).toBeNull();
  expect(screen.queryByText(record.content.body)).toBeNull();
  expect(screen.queryByText('原始说明.pdf')).toBeNull();
});

it('原说明回读失败只在原修订中恢复，撤下原因和附件仍可追溯', async () => {
  const read = vi
    .fn<() => Promise<unknown>>()
    .mockRejectedValueOnce(new ApiError(503001, '不可用'))
    .mockResolvedValue(record);
  openNote(read);
  const detail = within(await screen.findByRole('dialog'));
  fireEvent.click(await detail.findByRole('button', { name: '重新加载' }));
  await waitFor(() => expect(detail.getByText(record.content.body)).toBeVisible());
  expect(detail.getByText('标准更新')).toBeVisible();
  expect(detail.getByRole('link', { name: '原始说明.pdf' })).toHaveAttribute(
    'href',
    '/api/v1/business-notes/18/revisions/3/files/11',
  );
  expect(read).toHaveBeenCalledTimes(2);
});

/** 真实表单通过路由离开，附件和正文按一次提交共同核对。 */
function editNote() {
  const detail = {
    ...record,
    note: { ...record.note, version: 7, state: 'ACTIVE', title: record.content.title },
  };
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/datasources/options?'))
      return [{ id: '7', name: '样本库', lifecycle: 'ENABLED' }];
    if (path === '/business-notes/18') return detail;
    return { items: [detail.note], total: 1, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockReset().mockResolvedValue({ targetId: '18' });
  return {
    ...renderRoutedPage(<BusinessNotesPage />, '/business-notes?source=7', [
      'business-notes.view',
      'business-notes.submit',
      'business-notes.replace',
    ]),
    detail,
  };
}

/** 请求体中元数据以 JSON 文件传递，按实际上传内容解析。 */
async function metadata(body: unknown) {
  const reader = new FileReader();
  const done = new Promise<string>((resolve, reject) => {
    reader.onload = () => resolve(String(reader.result));
    reader.onerror = () => reject(reader.error);
  });
  reader.readAsText((body as FormData).get('metadata') as Blob);
  return JSON.parse(await done);
}
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));
it('后台刷新不能让基于旧正文和附件的编辑越过修订冲突', async () => {
  const { cache, detail } = editNote();
  await press('编辑');
  fireEvent.change(await screen.findByLabelText('业务说明'), { target: { value: '本次修订' } });
  await act(async () => {
    cache.setQueryData(['business-note', 'edit', '7', '18'], {
      ...detail,
      note: { ...detail.note, version: 8 },
      content: { ...detail.content, body: '另一位编辑的新内容', attachments: [] },
    });
  });
  vi.mocked(mutation).mockRejectedValueOnce(new ApiError(409001, '请重新载入'));
  await press('保存');
  await screen.findByText('请重新载入');
  expect(screen.getByLabelText('业务说明')).toHaveValue('本次修订');
  expect(await metadata(vi.mocked(mutation).mock.calls[0][2])).toMatchObject({
    body: '本次修订',
    expectedVersion: 7,
    sourceId: '7',
    keptAttachmentIds: ['11'],
  });
});

it('移除附件后拒绝空正文，原样重试复用编号，修改后重新提交并回到来源列表', async () => {
  const { router } = editNote();
  await press('编辑');
  await press('移除');
  const input = screen.getByLabelText('业务说明');
  fireEvent.change(input, { target: { value: '' } });
  await press('保存');
  await screen.findByText('请填写业务说明或选择附件。');
  expect(mutation).not.toHaveBeenCalled();
  vi.mocked(mutation)
    .mockRejectedValueOnce(new Error('响应中断'))
    .mockRejectedValueOnce(new Error('再次中断'));
  fireEvent.change(input, { target: { value: '修订日期' } });
  await press('保存');
  await screen.findByText('响应中断');
  await press('保存');
  await screen.findByText('再次中断');
  fireEvent.change(input, { target: { value: '修订采样日期' } });
  await press('保存');
  await screen.findByText('新增业务说明');
  const [first, retry, last] = vi.mocked(mutation).mock.calls;
  expect(first[4]).toBe(retry[4]);
  expect(last[4]).not.toBe(first[4]);
  expect(last[0]).toBe('/business-notes/18/revisions');
  expect(await metadata(last[2])).toMatchObject({ keptAttachmentIds: [], body: '修订采样日期' });
  expect(router.state.location.search).toBe('?source=7');
});

it('仅上传附件时忽略空文件，取消离开不丢失文件，最终按选定来源提交', async () => {
  const { container } = editNote();
  await press('新增业务说明');
  fireEvent.change(await screen.findByLabelText('说明标题'), { target: { value: '取样须知' } });
  const file = new File(['data'], '采样.csv', { type: 'text/csv' });
  fireEvent.change(container.querySelector('input[type=file]')!, {
    target: { files: [new File([], '空.txt'), file] },
  });
  await screen.findByText('采样.csv');
  expect(screen.queryByText('空.txt')).toBeNull();
  await press('取消');
  await press('继续编辑');
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  await press('保存');
  await screen.findByText('新增业务说明');
  const [path, , body] = vi.mocked(mutation).mock.calls[0];
  expect(path).toBe('/business-notes');
  expect(await metadata(body)).toMatchObject({ sourceId: '7', title: '取样须知' });
  expect((body as FormData).getAll('files').map((item) => (item as File).name)).toEqual([
    '采样.csv',
  ]);
});

/** 每个来源只恢复自己的已应用检索条件，详情地址不会带入其他来源。 */
it('从初始可用来源切出再切回，恢复原过滤条件并按当前源打开管理页', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/datasources/options?'))
      return [
        { id: '8', name: '停用库', lifecycle: 'DISABLED' },
        { id: '7', name: '样本库', lifecycle: 'ENABLED' },
      ];
    return { items: [], total: 0, pageNum: 1, pageSize: 10 };
  });
  // 切到数据源管理后卸载说明页，避免把来源编号误当成说明编号读取。
  const { router } = renderRoutedPage(
    <Routes>
      <Route path="/business-notes" element={<BusinessNotesPage />} />
      <Route path="/datasources" element={<div>数据源管理</div>} />
    </Routes>,
    '/business-notes?keyword=sample',
    ['sources.view', 'business-notes.view', 'business-notes.submit'],
  );
  await screen.findByText('新增业务说明');
  const choose = async (name: string) => {
    fireEvent.mouseDown(screen.getByLabelText('当前数据源'));
    fireEvent.click((await screen.findAllByText(name)).at(-1)!);
  };
  await choose('停用库');
  await waitFor(() => expect(router.state.location.search).toBe('?source=8'));
  expect(screen.queryByText('新增业务说明')).toBeNull();
  await choose('样本库');
  await waitFor(() => expect(router.state.location.search).toContain('keyword=sample'));
  await press('数据源详情');
  expect(await screen.findByText('数据源管理')).toBeVisible();
  expect(router.state.location.search).toBe('?detail=7');
});

/** 保存期间禁止导航和追加文件，失败返回原表单而不触发第二次保存。 */
it('保存未完成时拦截离开和拖入文件，响应失败后可继续编辑', async () => {
  const { router } = editNote();
  let reject!: (error: Error) => void;
  vi.mocked(mutation).mockImplementationOnce(
    () =>
      new Promise((_, fail) => {
        reject = fail;
      }),
  );
  await press('编辑');
  const input = await screen.findByLabelText('业务说明');
  fireEvent.change(input, { target: { value: '未提交说明' } });
  await press('保存');
  await waitFor(() => expect(input).toBeDisabled());
  const transfer = { types: ['Files'], dropEffect: 'copy' };
  expect(fireEvent.drop(screen.getByText('选择附件'), { dataTransfer: transfer })).toBe(false);
  expect(transfer.dropEffect).toBe('none');
  await act(async () => {
    await router.navigate('/datasources');
  });
  await screen.findByText('业务说明正在保存');
  expect(router.state.location.pathname).toBe('/business-notes');
  await act(async () => {
    reject(new Error('写入暂时失败'));
  });
  await screen.findByText('写入暂时失败');
  expect(input).toBeEnabled();
  expect(input).toHaveValue('未提交说明');
  expect(mutation).toHaveBeenCalledOnce();
});

it('撤下预览失败后保留原因，放弃确认可取消并重新核对', async () => {
  const compiled = { ...record.note, title: record.content.title, version: 4, state: 'ACTIVE' };
  const review = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(409001, '正在更新'))
    .mockResolvedValue({ changes: [], affected: [], warnings: [], reviewToken: 'review' });
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.startsWith('/datasources/options?'))
      return [{ id: '7', name: '样本库', lifecycle: 'ENABLED' }];
    if (path.endsWith('/state-preview')) return review(options?.body);
    return { items: [compiled], total: 1, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockReset().mockResolvedValue({ targetId: '18' });
  renderPage(<BusinessNotesPage />, '/business-notes?source=7', [
    'business-notes.view',
    'business-notes.withdraw',
  ]);
  await press('撤下');
  const dialog = within(await screen.findByRole('dialog'));
  const reason = dialog.getByRole('textbox');
  fireEvent.change(reason, { target: { value: ' 仅保留新版 ' } });
  await press('核对影响');
  await screen.findByText('正在更新');
  fireEvent.click(dialog.getByRole('button', { name: '取消' }));
  await press('继续编辑');
  expect(reason).toHaveValue(' 仅保留新版 ');
  await press('核对影响');
  await press('确认撤下业务说明');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0][2]).toEqual({
    action: 'WITHDRAW',
    expectedVersion: 4,
    reason: '仅保留新版',
    reviewToken: 'review',
  });
});
