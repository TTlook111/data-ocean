import { fireEvent, screen, waitFor } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api } from '../../shared/api';
import { renderPage } from '../../shared/test/renderPage';
import { BatchPublishDialog } from './KnowledgeBatchActions';
import type { ReleaseTask } from './types';

/**
 * 保留同批选择、任务版本和核对逻辑，只提供受控分页。
 */
vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
  api: vi.fn(),
}));

/**
 * 已选项来自不同页，切换搜索不改变版本或悄悄缩小批次。
 */
it('能用标题跨页组合待发布文档并按各自版本核对', async () => {
  const first = Array.from({ length: 100 }, (_, i) => ({
    id: String(i + 1),
    documentId: String(i + 1),
    title: '候选任务' + (i + 1),
    version: 2,
    status: 'READY_TO_PUBLISH',
  }));
  const current = { ...first[0], id: '201', version: 5, title: '当前文档' } as ReleaseTask;
  const last = { ...first[1], id: '101', documentId: '101', version: 7, title: '跨页文档' };
  const preview = vi.fn();
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.endsWith('/impact-preview')) {
      // 只记录待核对成员，不提交发布。
      preview(options?.body);
      return { rows: [], reviewToken: 'verified' };
    }
    const second = path.includes('pageNum=2');
    return { items: second ? [last] : first, total: 101, pageSize: 100, pageNum: second ? 2 : 1 };
  });
  renderPage(<BatchPublishDialog source="1" task={current} close={vi.fn()} />, '/', [
    'releases.publish',
  ]);
  const search = screen.getByRole('combobox');
  for (const title of ['候选任务2 · 2', '跨页文档 · 101']) {
    // 每次选择后重新打开检索，前一个已选项不能被新结果取代。
    fireEvent.mouseDown(search);
    fireEvent.change(search, { target: { value: title.split(' · ')[0] } });
    fireEvent.click(
      await screen.findByText(title, { selector: '.ant-select-item-option-content' }),
    );
  }
  fireEvent.click(screen.getByRole('button', { name: '核对发布范围' }));
  await waitFor(() =>
    expect(preview).toHaveBeenCalledWith({
      members: [
        { taskId: '201', expectedVersion: 5 },
        { taskId: '2', expectedVersion: 2 },
        { taskId: '101', expectedVersion: 7 },
      ],
    }),
  );
  expect(
    vi.mocked(api).mock.calls.filter(([url]) => url.includes('READY_TO_PUBLISH')),
  ).toHaveLength(2);
});
