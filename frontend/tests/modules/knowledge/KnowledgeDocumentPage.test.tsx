import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { controlAccessibility } from '../../../src/shared/controlAccessibility';
import { SessionContext } from '../../../src/shared/session';
import { KnowledgeDocumentPage } from '../../../src/modules/knowledge/KnowledgeDocumentPage';

/** 保留路由、离开保护、编辑表单与真实对话框，只替换服务调用。 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

// 原稿、备注和正式依据互相独立，确认时只替换本节。
const approved = { title: '站点编号', body: '按站点唯一标识' };
const target = { objectId: '3', kind: 'COLUMN', targetId: '4' };
const previewPath = '/knowledge/sources/2/documents/section-preview';

/**
 * 以真实草稿入口打开带固定治理修订的原稿。
 */
async function editChapter(
  preview: () => Promise<typeof approved>,
  editorNote = '人工备注',
  canConfirm = false,
) {
  vi.mocked(api).mockImplementation(async (path) => {
    // 当前资料只允许编辑这一个来源。
    if (path.startsWith('/datasources/options'))
      return [{ id: '2', name: '站点库', lifecycle: 'ENABLED' }];
    if (path === previewPath) return preview();
    if (path.startsWith('/knowledge/sources/2/documents/8?')) {
      return {
        revisionId: '10',
        document: { id: '8', version: 3, state: 'DRAFT', headRevisionId: '10' },
        content: {
          title: '站点',
          purpose: '检修',
          questions: ['如何编号'],
          sections: [{ title: '旧编号', body: '原始说明', editorNote }],
        },
        history: [],
        references: [
          { sectionIndex: 0, selected: true, target, label: '站点', factRevisionId: '11' },
        ],
      };
    }
    return { items: [], total: 0, pageNum: 1, pageSize: 30 };
  });
  const router = createMemoryRouter(
    [{ path: '/knowledge/:id', element: <KnowledgeDocumentPage /> }],
    {
      initialEntries: [
        { pathname: '/knowledge/8', search: '?source=2', state: { editVersion: 3 } },
      ],
    },
  );
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <ConfigProvider
      {...controlAccessibility}
      button={{ autoInsertSpace: false }}
      theme={{ token: { motion: false } }}
    >
      <App>
        <QueryClientProvider client={client}>
          {/* 只有核对确认入口的用例才授予文档确认权。 */}
          <SessionContext.Provider
            value={{
              userId: '1',
              username: 'fixture',
              displayName: '编辑人',
              version: 1,
              mustChangePassword: false,
              securityVersion: '1',
              permissionCodes: [
                'knowledge.view',
                'knowledge.edit',
                ...(canConfirm ? ['knowledge.confirm'] : []),
              ],
            }}
          >
            <RouterProvider router={router} />
          </SessionContext.Provider>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  fireEvent.click(await screen.findByRole('button', { name: '旧编号' }));
  const button = screen.getByRole('button', { name: '核对治理正文' });
  await waitFor(() => expect(button).toBeEnabled());
  return button;
}

/**
 * 业务拒绝必须退出遮罩，保留原稿并让键盘可直接进入编辑，不能重复提交。
 */
it('正文确认失败后读到章节错误并能继续编辑', async () => {
  const reason = '第 1 节与治理依据不一致，请在编辑页核对正文';
  vi.mocked(mutation).mockRejectedValueOnce(new Error(reason));
  await editChapter(async () => approved, '原始备注', true);
  fireEvent.click(screen.getByRole('button', { name: '取消' }));
  const approve = await screen.findByRole('button', { name: '确认文档' });
  approve.focus();
  fireEvent.click(approve);
  const dialog = await screen.findByRole('dialog');
  fireEvent.click(within(dialog).getByRole('button', { name: '确认当前修订' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(await screen.findByText(reason)).toBeVisible();
  const edit = screen.getByRole('button', { name: '编辑草稿' });
  await waitFor(() => expect(edit).toHaveFocus());
  expect(edit).toHaveAccessibleDescription(reason);
  fireEvent.click(edit);
  fireEvent.click(await screen.findByRole('button', { name: '旧编号' }));
  expect(screen.getByLabelText('章节正文')).toHaveValue('原始说明');
  expect(screen.getByLabelText('编辑备注（不参与问数）')).toHaveValue('原始备注');
  expect(mutation).toHaveBeenCalledTimes(1);
});

/**
 * 保留当前稿和明确采纳走同一个真实弹窗，取消不应产生未保存状态。
 */
it('按原修订核对，取消不动稿，采纳后保留原稿和人工备注', async () => {
  const button = await editChapter(async () => approved);
  // fireEvent.click 不会像桌面按键那样先把焦点移到按钮上。
  button.focus();
  fireEvent.click(button);
  const dialog = within(await screen.findByRole('dialog'));
  await waitFor(() => expect(dialog.getByText('原始说明')).toBeVisible());
  expect(dialog.getByText(approved.body)).toBeVisible();
  const request = vi.mocked(api).mock.calls.find(([path]) => path === previewPath)?.[1];
  expect(request?.body).toMatchObject({
    title: '旧编号',
    body: '原始说明',
    facts: [{ ...target, revisionId: '11' }],
  });
  expect(JSON.stringify(request)).not.toContain('人工备注');
  fireEvent.click(dialog.getByRole('button', { name: '保留当前稿' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  // 键盘离开对照窗口后应该能接着操作当前章，不能从页面顶部重新导航。
  await waitFor(() => expect(button).toHaveFocus());
  expect(screen.getByLabelText('章节正文')).toHaveValue('原始说明');
  expect(screen.getByRole('button', { name: '保存草稿' })).toBeDisabled();

  await waitFor(() => expect(button).toBeEnabled());
  fireEvent.click(button);
  fireEvent.click(await screen.findByRole('button', { name: '采用治理正文' }));
  await waitFor(() => expect(screen.getByLabelText('章节正文')).toHaveValue(approved.body));
  await waitFor(() => expect(button).toHaveFocus());
  expect(screen.getByLabelText('章节名称')).toHaveValue(approved.title);
  expect(screen.getByLabelText('编辑备注（不参与问数）')).toHaveValue(
    '人工备注\n\n旧编号\n原始说明',
  );
  expect(screen.getByRole('button', { name: '保存草稿' })).toBeEnabled();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 异步请求晚于人工输入时不能覆盖新稿或弹出已经失效的比较。
 */
it.each(['继续编辑', '取消编辑'])('核对返回前%s时忽略原请求', async (action) => {
  let finish!: (value: typeof approved) => void;
  const pending = new Promise<typeof approved>((resolve) => {
    // 由测试明确控制服务完成时机。
    finish = resolve;
  });
  const preview = vi.fn(() => pending);
  const button = await editChapter(preview);
  fireEvent.click(button);
  await waitFor(() => expect(preview).toHaveBeenCalledOnce());
  if (action === '继续编辑') {
    fireEvent.change(screen.getByLabelText('章节正文'), { target: { value: '新写内容' } });
  } else {
    fireEvent.click(screen.getByRole('button', { name: '取消' }));
    await screen.findByRole('button', { name: '编辑草稿' });
  }
  await act(async () => {
    // 等待模拟服务真实返回，避免在核对完成之前做空断言。
    finish(approved);
    await pending;
  });
  if (action === '继续编辑') {
    await waitFor(() => expect(button).toBeEnabled());
    expect(screen.getByLabelText('章节正文')).toHaveValue('新写内容');
  }
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 内容一致时无需决策，原稿与备注超出保存上限时不可静默丢弃人工内容。
 */
it.each([false, true])('一致或备注过长时不替换正文（超长 %s）', async (tooLong) => {
  const button = await editChapter(
    async () => (tooLong ? approved : { title: '旧编号', body: '原始说明' }),
    tooLong ? '原'.repeat(24000) : '原备注',
  );
  fireEvent.click(button);
  await screen.findByText(
    tooLong ? '原稿和备注过长，请先整理本节的编辑备注' : '本节与治理依据一致',
  );
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(screen.getByLabelText('章节正文')).toHaveValue('原始说明');
  expect(screen.getByRole('button', { name: '保存草稿' })).toBeDisabled();
});
