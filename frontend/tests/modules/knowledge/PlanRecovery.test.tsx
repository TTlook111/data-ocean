import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { Routes, Route } from 'react-router';
import { KnowledgePlanPage } from '../../../src/modules/knowledge/KnowledgePlanPage';
// 页面路由和任务缓存均使用正式组件。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
const endpoint = '/knowledge/sources/3/plans';
const report = {
  state: 'SUCCEEDED',
  facts: [
    { number: 1, label: '通行事件' },
    { number: 2, label: '时间范围' },
  ],
  documents: [
    {
      title: '区域通行量',
      purpose: '按区统计',
      basis: [1],
      questions: ['通行多少次'],
      exclusions: [],
      gaps: [],
      existingDocumentId: '12',
    },
  ],
  existingDocuments: [{ id: '12', title: '园区通行规则' }],
};
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));
/** 规划编号与后续正文任务独立，分别追踪原命令和原来源。 */
function open(id: string) {
  const read = vi.fn().mockResolvedValue(report);
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/datasources/options?'))
      return [{ id: '3', name: '通行记录库', lifecycle: 'ENABLED' }];
    if (url === endpoint + '/8') return read();
    if (url.endsWith('/draft-generations/42'))
      return { state: 'FAILED', failureCode: 'MODEL_RESULT_UNKNOWN' };
    throw new Error('未声明的任务路径');
  });
  return {
    read,
    ...renderRoutedPage(
      <Routes>
        <Route path="/knowledge/plans/:id" element={<KnowledgePlanPage />} />
      </Routes>,
      '/knowledge/plans/' + id + '?source=3',
      ['knowledge.generate', 'knowledge.edit', 'knowledge.view'],
    ),
  };
}
it('规划回执缺号后同内容重试，按原建议发起更新，失败可回到规划', async () => {
  const { router, cache } = open('new');
  vi.mocked(mutation)
    .mockResolvedValueOnce({})
    .mockResolvedValueOnce({ targetId: '8' })
    .mockResolvedValue({ targetId: '42' });
  fireEvent.change(await screen.findByLabelText('业务目标'), { target: { value: ' 按区核对 ' } });
  await press('生成规划');
  await screen.findByText('暂未取得规划编号，请再次核对本次提交');
  await press('生成规划');
  await screen.findByText(/未引用 · 2 · 时间范围/);
  expect(vi.mocked(mutation).mock.calls[0]).toEqual(vi.mocked(mutation).mock.calls[1]);
  expect(vi.mocked(mutation).mock.calls[0][2]).toEqual({ goal: '按区核对' });
  expect(screen.getByRole('link', { name: '园区通行规则' })).toHaveAttribute(
    'href',
    '/knowledge/12?source=3',
  );
  await press('核对更新范围');
  await press('生成更新建议');
  await waitFor(() =>
    expect(cache.getQueryData(['knowledge-plan', '3', '8'])).toMatchObject({
      draftTasks: [{ suggestionIndex: 0, id: '42' }],
    }),
  );
  expect(vi.mocked(mutation).mock.calls[2][0]).toBe(endpoint + '/8/draft-generations');
  await press('重新规划');
  await waitFor(() => expect(router.state.location.pathname).toBe('/knowledge/plans/new'));
  expect(screen.getByLabelText('业务目标')).toHaveValue('');
});

it('规划重读被拒后隐藏已有建议与重新规划按钮', async () => {
  const { cache, read } = open('8');
  await screen.findByText('重新规划');
  read.mockRejectedValue(new ApiError(403003, '无权查看'));
  await act(async () => {
    await cache.invalidateQueries({ queryKey: ['knowledge-plan'] });
  });
  await screen.findByText('当前无权查看这些内容');
  expect(screen.queryByText('区域通行量')).toBeNull();
  expect(screen.queryByText('重新规划')).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});
