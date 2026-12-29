import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api, ApiError } from '../../shared/api';
import { renderPage } from '../../shared/test/renderPage';
import { BusinessNotesPage } from './BusinessNotesPage';

// 使用真实数据源选择和详情路由，只隔离网络。
vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
  api: vi.fn(),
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
  await waitFor(() => expect(screen.getByText('该业务说明不属于当前数据源')).toBeVisible());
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
