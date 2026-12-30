import { fireEvent, screen, waitFor } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { ReleaseScopeAdjustment } from '../../../src/modules/knowledge/ReleaseScopeAdjustment';
import { renderPage } from '../../helpers/renderPage';
import { BatchPublishDialog } from '../../../src/modules/knowledge/KnowledgeBatchActions';
import type { ReleaseTask } from '../../../src/modules/knowledge/types';

/**
 * 保留同批选择、任务版本和核对逻辑，只提供受控分页。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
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
  // 服务若没有回送这三项的实际核对结果，空清单不能开放正式提交。
  await screen.findByText('核对结果与所选文档不一致，请重新核对');
  expect(screen.queryByRole('button', { name: '确认整批发布' })).toBeNull();
});

/**
 * 服务按编号重排成员不改变预检版本，混入其他任务、重复任务或成员被阻断时不能提交。
 */
it.each(['完整', '替换', '重复', '未通过'])('服务回读批次范围为%s', async (mode) => {
  const task = {
    id: '9',
    documentId: '10',
    version: 4,
    title: '本篇',
    status: 'READY_TO_PUBLISH',
  } as ReleaseTask;
  const extra = { id: '2', documentId: '20', version: 6, title: '另一篇' };
  const path = '/knowledge/sources/1/publication-batches';
  const rows = [
    { taskId: '2', title: '另一篇', currentRevision: 2, targetRevision: 3, issue: null },
    {
      taskId: mode === '重复' ? '2' : mode === '替换' ? '7' : '9',
      title: '本篇',
      currentRevision: null,
      targetRevision: 1,
      issue: mode === '未通过' ? '需要重审' : null,
    },
  ];
  vi.mocked(api).mockImplementation(async (url) => {
    if (url === path + '/impact-preview') return { reviewToken: 'reviewed', rows };
    if (url === path + '/51') return { id: '51', status: 'PUBLISHED', rollback: null, rows };
    return { items: [extra], total: 1, pageNum: 1, pageSize: 100 };
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '51' });
  renderPage(<BatchPublishDialog source="1" task={task} close={vi.fn()} />, '/', [
    'releases.publish',
  ]);
  fireEvent.mouseDown(screen.getByRole('combobox'));
  fireEvent.click(
    await screen.findByText('另一篇 · 2', { selector: '.ant-select-item-option-content' }),
  );
  fireEvent.click(screen.getByRole('button', { name: '核对发布范围' }));
  if (mode !== '完整') {
    await screen.findByText('核对结果与所选文档不一致，请重新核对');
    expect(mutation).not.toHaveBeenCalled();
    return;
  }
  fireEvent.click(await screen.findByRole('button', { name: '确认整批发布' }));
  await screen.findByText('已发布');
  expect(mutation).toHaveBeenCalledWith(
    path,
    'POST',
    {
      members: [
        { taskId: '9', expectedVersion: 4 },
        { taskId: '2', expectedVersion: 6 },
      ],
      reviewToken: 'reviewed',
    },
    'releases.publish',
    expect.any(String),
  );
});

/**
 * 调整原任务时，文档未换版不可提交，已换版仍须使用当前任务的并发版本。
 */
it('调整文档范围只提交用户刚刚核对的修订', async () => {
  const task = {
    id: '9',
    documentId: '10',
    documentRevisionId: '20',
    candidateId: '2',
    version: 4,
    title: '本篇',
    status: 'BUILD_FAILED',
  } as ReleaseTask;
  const close = vi.fn();
  const refresh = vi.fn(async () => 4);
  let revision = '20';
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.includes('document-options'))
      return { items: [{ id: '10', title: '本篇' }], pageNum: 1, pageSize: 20, total: 1 };
    return {
      documentReady: true,
      documentTitle: '本篇',
      documentId: '10',
      documentRevisionId: revision,
      documentRevisionNumber: revision === '20' ? 1 : 2,
      baseRevisionNumber: 1,
      reviewedTests: 2,
      embeddingRevisionId: '5',
      issues: [],
    };
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '9' });
  renderPage(
    <ReleaseScopeAdjustment
      source="1"
      path="/tasks/9"
      task={task}
      revision={1}
      checking={false}
      onClose={close}
      refresh={refresh}
    />,
    '/',
    ['releases.build'],
  );
  await screen.findByLabelText('核对本批完整范围');
  const submit = screen.getByRole('button', { name: '确认调整' });
  expect(submit).toBeDisabled();
  revision = '21';
  fireEvent.click(screen.getByRole('button', { name: '重新核对' }));
  await screen.findByText('原候选将保留在历史中，新范围需重新构建。');
  await waitFor(() => expect(submit).toBeEnabled());
  fireEvent.click(submit);
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/tasks/9/scope-adjustments',
    'POST',
    { documentId: '10', documentRevisionId: '21', expectedVersion: 4 },
    'releases.build',
    expect.any(String),
  );
});
