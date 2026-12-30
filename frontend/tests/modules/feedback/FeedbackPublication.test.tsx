import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { MemoryRouter } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import type { FeedbackChapter } from '../../../src/modules/feedback/types';
import { FeedbackPublication } from '../../../src/modules/feedback/FeedbackPublication';
import type { IssueDetail } from '../../../src/modules/feedback/types';

// 保留真实发布确认、查询和反馈登记过程，只替换传输接口。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

const root = '/knowledge/sources/2';
const issue: IssueDetail = {
  issue: {
    id: '9',
    sourceId: '2',
    sourceName: '计量验收源',
    status: 'IN_PROGRESS',
    origin: 'QUERY_KNOWLEDGE_GAP',
    assigneeId: '1',
    assigneeName: '办理人',
    updatedAt: '2026-12-08T07:00:00Z',
  },
  version: 12,
  direction: 'KNOWLEDGE',
  canAssign: true,
  canReview: true,
  evidenceRestricted: false,
  question: null,
  reports: [],
  activities: [],
  latestReview: null,
};
const chapters: FeedbackChapter[] = [
  {
    documentId: '30',
    chapterIndex: 0,
    title: '能耗口径',
    sectionTitle: '净额',
    baselineRevisionId: '31',
    confirmedRevisionId: '32',
    bindingId: null,
  },
  {
    documentId: '40',
    chapterIndex: 0,
    title: '月末核对',
    sectionTitle: '核对依据',
    baselineRevisionId: '41',
    confirmedRevisionId: '42',
    bindingId: null,
  },
];

/**
 * 按场景重建发布状态和命令回执，避免复用之前的生效版本。
 */
beforeEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});

/**
 * 使用相同的确认控件和独立的查询缓存。
 */
function mount(items: FeedbackChapter[]) {
  const close = vi.fn();
  const refresh = vi.fn().mockResolvedValue(undefined);
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={new QueryClient()}>
          <MemoryRouter>
            <FeedbackPublication detail={issue} chapters={items} close={close} refresh={refresh} />
          </MemoryRouter>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return { close, refresh };
}

/**
 * 模态只登记真实知识批次的完整生效集合。
 */
it('两篇待发布文档使用一次正式批次，随后关联反馈', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    for (const item of chapters) {
      if (path === root + '/documents/' + item.documentId) {
        return { document: { confirmedRevisionId: item.confirmedRevisionId } };
      }
      if (path.startsWith(root + '/releases?documentId=' + item.documentId)) {
        return {
          items: [
            {
              id: 'task-' + item.documentId,
              version: 4,
              documentRevisionId: item.confirmedRevisionId,
              status: 'READY_TO_PUBLISH',
            },
          ],
        };
      }
      if (path === root + '/releases/task-' + item.documentId + '/publication') {
        return {
          state: 'PUBLISHED',
          active: { id: 'binding-' + item.documentId, batchId: 'batch-9' },
        };
      }
    }
    if (path === root + '/publication-batches/impact-preview') return { reviewToken: 'checked' };
    if (path === root + '/publication-batches/batch-9') return { status: 'PUBLISHED' };
    throw new Error('未预期的发布读取 ' + path);
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: 'batch-9' });
  const { close, refresh } = mount(chapters);
  expect(await screen.findByText('能耗口径')).toBeInTheDocument();
  expect(screen.getByText('月末核对')).toBeInTheDocument();
  const documents = within(screen.getByRole('list', { name: '发布文档' })).getAllByRole('listitem');
  expect(within(documents[0]).getByText('净额')).toBeInTheDocument();
  expect(within(documents[0]).getByRole('link', { name: '核对构建与验证' })).toHaveAttribute(
    'href',
    '/releases/task-30?source=2',
  );
  expect(within(documents[1]).getByText('核对依据')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '确认发布' })).toBeDisabled();
  fireEvent.click(screen.getByRole('checkbox', { name: '已核对受影响内容和原问题的覆盖范围' }));
  fireEvent.click(screen.getByRole('button', { name: '确认发布' }));

  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(refresh).toHaveBeenCalledOnce();
  expect(mutation).toHaveBeenNthCalledWith(
    1,
    root + '/publication-batches',
    'POST',
    {
      members: [
        { taskId: 'task-30', expectedVersion: 4 },
        { taskId: 'task-40', expectedVersion: 4 },
      ],
      reviewToken: 'checked',
    },
    'releases.publish',
    expect.any(String),
  );
  expect(mutation).toHaveBeenNthCalledWith(
    2,
    '/feedback/issues/9/knowledge-results',
    'POST',
    expect.objectContaining({ batchId: 'batch-9', bindingIds: ['binding-30', 'binding-40'] }),
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 定向返工只恢复尚未关联的新单份发布，已经有效的章节不被重新发布。
 */
it('返工单份已切换时复用正式回执并保留其他成员', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === root + '/documents/30') return { document: { confirmedRevisionId: '32' } };
    if (path.startsWith(root + '/releases?documentId=30')) {
      return {
        items: [{ id: 'task-30', version: 4, documentRevisionId: '32', status: 'PUBLISHED' }],
      };
    }
    if (path === root + '/releases/task-30/publication') {
      return { state: 'PUBLISHED', active: { id: 'new-30', batchId: null } };
    }
    throw new Error('未预期的返工读取 ' + path);
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '9' });
  const { close } = mount([chapters[0], { ...chapters[1], bindingId: 'retained-40' }]);
  expect(await screen.findByText('能耗口径')).toBeInTheDocument();
  expect(screen.queryByText('月末核对')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('checkbox', { name: '已核对受影响内容和原问题的覆盖范围' }));
  fireEvent.click(screen.getByRole('button', { name: '关联生效版本' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledOnce();
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/9/knowledge-results',
    'POST',
    expect.objectContaining({ batchId: null, bindingIds: ['new-30'] }),
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 单份返工只有匹配本轮核对的修订才能发布。
 */
it('单篇返工沿用单文档发布接口并回读生效版本', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === root + '/documents/30') return { document: { confirmedRevisionId: '32' } };
    if (path.startsWith(root + '/releases?documentId=30')) {
      return {
        items: [
          { id: 'old-task', version: 5, documentRevisionId: '31', status: 'PUBLISHED' },
          { id: 'task-30', version: 4, documentRevisionId: '32', status: 'READY_TO_PUBLISH' },
        ],
      };
    }
    if (path === root + '/releases/task-30/impact-preview')
      return { reviewToken: 'single-reviewed' };
    if (path === root + '/releases/task-30/publication') {
      return { state: 'PUBLISHED', active: { id: 'new-30', batchId: null } };
    }
    throw new Error('未预期的发布请求 ' + path);
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '9' });
  const { close } = mount([chapters[0], { ...chapters[1], bindingId: 'retained-40' }]);
  expect(await screen.findByText('能耗口径')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('checkbox', { name: '已核对受影响内容和原问题的覆盖范围' }));
  fireEvent.click(screen.getByRole('button', { name: '确认发布' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenNthCalledWith(
    1,
    root + '/releases/task-30/publish',
    'POST',
    { expectedVersion: 4, reviewToken: 'single-reviewed' },
    'releases.publish',
    expect.any(String),
  );
  expect(mutation).toHaveBeenNthCalledWith(
    2,
    '/feedback/issues/9/knowledge-results',
    'POST',
    expect.objectContaining({ bindingIds: ['new-30'], batchId: null }),
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 任务构建与验证未齐时，只给出对应准备入口。
 */
it('整批发布缺少准备任务时保持确认禁用', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === root + '/documents/30') return { document: { confirmedRevisionId: '32' } };
    if (path === root + '/documents/40') return { document: { confirmedRevisionId: '42' } };
    if (path.startsWith(root + '/releases?documentId=30')) {
      return {
        items: [
          { id: 'task-30', version: 4, documentRevisionId: '32', status: 'AWAITING_JUDGMENT' },
        ],
      };
    }
    if (path.startsWith(root + '/releases?documentId=40')) return { items: [] };
    throw new Error('未预期的准备请求 ' + path);
  });
  mount(chapters);
  expect(await screen.findByText('待裁定')).toBeInTheDocument();
  expect(screen.getByText('待准备')).toBeInTheDocument();
  expect(screen.getByRole('link', { name: '准备发布' })).toHaveAttribute(
    'href',
    '/releases?source=2&prepare=1&prepareDocument=40',
  );
  fireEvent.click(screen.getByRole('checkbox', { name: '已核对受影响内容和原问题的覆盖范围' }));
  expect(screen.getByRole('button', { name: '确认发布' })).toBeDisabled();
  expect(mutation).not.toHaveBeenCalled();
});
