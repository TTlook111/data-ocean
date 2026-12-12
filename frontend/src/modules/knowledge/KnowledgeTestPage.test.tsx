import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, mutation } from '../../shared/api';
import { SessionContext } from '../../shared/session';
import { KnowledgeTestPage } from './KnowledgeTestPage';

/**
 * 页面使用真实题目表单和离开保护，只替换业务接口。
 */
vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 当前题关联的文档在选项第二页，题单和详情带有各自的确认文档快照。
 */
function openTests(scenario: string) {
  const doc = { id: '101', title: '旧仓盘点', revisionId: '8' };
  const test = {
    id: '9',
    question: '有多少种库存？',
    revisionId: '1',
    state: 'DRAFT',
    version: 2,
    documentId: doc.id,
    confirmedDocument: doc,
  };
  const oldRevision = scenario === '重绑' || scenario === '任务';
  const path = '/knowledge/sources/1/test-cases';
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/datasources/options'))
      return [{ id: '1', name: '库存源', lifecycle: 'ENABLED' }];
    if (url.startsWith(path + '/document-options?')) {
      // 筛选器不可用时仍能从列表和详情读取题目。
      if (scenario !== '筛选') throw new Error('选项加载失败');
      const second = url.includes('pageNum=2');
      const first = Array.from({ length: 100 }, (_, i) => ({
        ...doc,
        id: String(i + 1),
        title: '其他文档' + i,
      }));
      return { items: second ? [doc] : first, total: 101, pageNum: second ? 2 : 1, pageSize: 100 };
    }
    if (url.includes('/facts?')) return [];
    if (url === path + '/9') {
      // 固定初始题目依据和可编辑原文。
      return {
        test,
        content: {
          mode: 'NUMERIC',
          coverage: 'CAPABILITY',
          question: test.question,
          evidence: '人工盘点',
          documentRevisionId: oldRevision ? '7' : '8',
        },
      };
    }
    return { items: [test], total: 1, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '9' });
  const state =
    scenario === '任务'
      ? {
          releaseTestReturn: {
            taskId: '3',
            search: '?source=1',
            document: { ...doc, title: '发布限定文档', revisionId: '7' },
          },
        }
      : null;
  const router = createMemoryRouter([{ path: '/test-cases', element: <KnowledgeTestPage /> }], {
    initialEntries: [{ pathname: '/test-cases', search: '?source=1', state }],
  });
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          {/* 只有题单权限，不能借文档选项读取正文。 */}
          <SessionContext.Provider
            value={{
              userId: '1',
              username: 'fixture',
              displayName: '测试',
              version: 1,
              mustChangePassword: false,
              securityVersion: '1',
              permissionCodes: ['test-cases.view', 'test-cases.edit', 'releases.view'],
            }}
          >
            <RouterProvider router={router} />
          </SessionContext.Provider>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return path;
}

/**
 * 输入完整标题后能选中后续页的文档并查询该文档。
 */
it('可按第 101 份文档的标题筛选标准题', async () => {
  const path = openTests('筛选');
  const search = await screen.findByRole('combobox', { name: '关联文档' });
  await waitFor(() => expect(search).toBeEnabled());
  fireEvent.mouseDown(search);
  fireEvent.change(search, { target: { value: '旧仓盘点' } });
  fireEvent.click(
    await screen.findByText('旧仓盘点', { selector: '.ant-select-item-option-content' }),
  );
  await waitFor(() =>
    expect(
      vi
        .mocked(api)
        .mock.calls.some(([url]) => url.startsWith(path + '?') && url.includes('documentId=101')),
    ).toBe(true),
  );
});

/**
 * 选项读取失败不阻塞独立详情，新修订须主动重绑，任务入口的指定修订优先。
 */
it.each(['编辑', '重绑', '任务'])('独立读取关联文档与依据，%s', async (scenario) => {
  const path = openTests(scenario);
  const title = scenario === '任务' ? '发布限定文档' : '旧仓盘点';
  const list = await screen.findByLabelText('标准题列表');
  expect(await within(list).findByText(title)).toBeInTheDocument();
  fireEvent.click(within(list).getByText('有多少种库存？'));
  const editor = within(await screen.findByLabelText('标准题详情'));
  expect(editor.getByText(title, { selector: '.knowledge-test-context span' })).toBeVisible();
  if (scenario === '重绑') {
    // 重绑之前不请求失效修订的治理依据。
    expect(vi.mocked(api).mock.calls.some(([url]) => url.includes('/facts?'))).toBe(false);
    fireEvent.click(editor.getByText('重新绑定依据'));
  }
  const revisionId = scenario === '任务' ? '7' : '8';
  await waitFor(() =>
    expect(api).toHaveBeenCalledWith(path + '/document-options/101/facts?revisionId=' + revisionId),
  );
  fireEvent.change(editor.getByLabelText('数据与判定依据'), { target: { value: '复核盘点结果' } });
  fireEvent.click(editor.getByText('保存草稿'));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      path + '/9/draft',
      'PUT',
      expect.objectContaining({
        documentId: '101',
        documentRevisionId: revisionId,
        evidence: '复核盘点结果',
      }),
      'test-cases.edit',
      expect.any(String),
    ),
  );
});
