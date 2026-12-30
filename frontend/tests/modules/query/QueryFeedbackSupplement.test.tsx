import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { beforeEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { QueryFeedbackSupplement } from '../../../src/modules/query/QueryFeedbackSupplement';

// 真实表单、弹窗与查询刷新共用，接口由用例提供。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 主动补充和回复用各自状态模拟当前原问证据。
 */
const path = '/query/requests/answer-8/feedback-supplements';
const pending = {
  id: 'follow-8',
  prompt: '请说明库存业务日',
  answer: null,
  requestedAt: '2026-11-23T08:00:00Z',
  answeredAt: null,
};
// 同一原问下发起的另一条补充。
const nextRequest = { ...pending, id: 'follow-9', prompt: '请核对门店名称' };
const state = { version: 4, status: 'PENDING_SUPPLEMENT', canSubmit: true, entries: [pending] };

/**
 * 按当前反馈的补充权限重建读写结果，避免沿用上一轮提交状态。
 */
beforeEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});

/**
 * 普通问数无补充区域，已有反馈仍在原卡片上独立回看。
 */
function mount(awaitIntake = false) {
  const cache = new QueryClient();
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <QueryFeedbackSupplement requestId="answer-8" awaitIntake={awaitIntake} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return cache;
}

/**
 * 只回复当前原问，提交后更新实际状态及已回复正文。
 */
it('原提问人从本轮问数回复必要补充', async () => {
  vi.mocked(api)
    .mockResolvedValueOnce(state)
    .mockResolvedValue({
      ...state,
      version: 5,
      status: 'IN_PROGRESS',
      canSubmit: false,
      entries: [{ ...pending, answer: '以闭店盘点为准', answeredAt: '2026-11-23T09:00:00Z' }],
    });
  vi.mocked(mutation).mockResolvedValue({ version: 5 });
  mount();
  fireEvent.click(await screen.findByRole('button', { name: '回复补充请求' }));
  const dialog = within(await screen.findByRole('dialog', { name: '补充业务说明' }));
  await waitFor(() => expect(dialog.getByText(pending.prompt)).toBeVisible());
  fireEvent.change(dialog.getByLabelText('业务补充说明'), {
    target: { value: ' 以闭店盘点为准 ' },
  });
  fireEvent.click(dialog.getByRole('button', { name: '提交补充' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      path,
      'POST',
      { expectedVersion: 4, supplementId: 'follow-8', answer: '以闭店盘点为准' },
      'query.view',
      expect.any(String),
    ),
  );
  expect(await screen.findByText('处理中')).toBeVisible();
  expect(screen.getByText('以闭店盘点为准')).toBeVisible();
});

/**
 * 取消后仍在同一张问数卡片，新的回复或主动补充必须从空白表单开始。
 */
it.each([
  ['回复补充请求', nextRequest],
  ['补充业务说明', undefined],
] as const)('取消旧回复后重新打开「%s」不会提交旧正文', async (action, next) => {
  vi.mocked(api)
    .mockResolvedValueOnce(state)
    .mockResolvedValue({ ...state, version: 6, entries: next ? [next] : [] });
  vi.mocked(mutation).mockResolvedValue({ version: 7 });
  const cache = mount();
  fireEvent.click(await screen.findByRole('button', { name: '回复补充请求' }));
  const previous = within(await screen.findByRole('dialog'));
  fireEvent.change(previous.getByLabelText('业务补充说明'), {
    target: { value: '以闭店盘点为准' },
  });
  fireEvent.click(previous.getByRole('button', { name: /取\s*消/ }));

  // 等卡片读到新状态再打开，防止同名入口仍指向旧请求。
  await act(() => cache.invalidateQueries({ queryKey: ['feedback-supplement', 'answer-8'] }));
  await waitFor(() => expect(screen.queryByText(pending.prompt)).not.toBeInTheDocument());
  fireEvent.click(screen.getByRole('button', { name: action }));
  const dialog = within(await screen.findByRole('dialog'));
  const input = dialog.getByLabelText('业务补充说明');
  const submit = dialog.getByRole('button', { name: '提交补充' });
  // 输入框的读屏说明也只能引用当前请求。
  if (next) {
    expect(input).toHaveAccessibleDescription(next.prompt);
  } else {
    // 主动补充没有关联要求。
    expect(input).not.toHaveAttribute('aria-describedby');
  }
  expect(input).toHaveValue('');
  expect(submit).toBeDisabled();
  fireEvent.click(submit);
  expect(mutation).not.toHaveBeenCalled();

  // 只有重新填写的正文可以和新版本一起提交。
  fireEvent.change(input, { target: { value: '城北门店' } });
  fireEvent.click(submit);
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      path,
      'POST',
      { expectedVersion: 6, supplementId: next?.id, answer: '城北门店' },
      'query.view',
      expect.any(String),
    ),
  );
});

/**
 * 同一请求版本冲突只更新版本，主动补充也保留正文且不携带请求编号。
 */
it.each([
  ['回复补充请求', [pending]],
  ['补充业务说明', []],
] as const)('「%s」读取同一请求的新版本后保留草稿', async (action, entries) => {
  vi.mocked(api)
    .mockResolvedValueOnce({ ...state, entries })
    .mockResolvedValue({ ...state, version: 5, entries });
  vi.mocked(mutation)
    .mockRejectedValueOnce(new ApiError(409001, '事项已更新'))
    .mockResolvedValue({ version: 6 });
  mount(true);
  fireEvent.click(await screen.findByRole('button', { name: action }));
  const original = within(await screen.findByRole('dialog', { name: '补充业务说明' }));
  fireEvent.change(original.getByLabelText('业务补充说明'), { target: { value: '补齐商品规格' } });
  // 关闭后重新打开同一请求也能继续编辑。
  fireEvent.click(original.getByRole('button', { name: /取\s*消/ }));
  fireEvent.click(screen.getByRole('button', { name: action }));
  const dialog = within(await screen.findByRole('dialog'));
  expect(dialog.getByLabelText('业务补充说明')).toHaveValue('补齐商品规格');
  fireEvent.click(dialog.getByRole('button', { name: '提交补充' }));
  fireEvent.click(await dialog.findByRole('button', { name: '读取最新请求' }));
  await waitFor(() => expect(dialog.getByRole('button', { name: '提交补充' })).toBeEnabled());
  expect(dialog.getByLabelText('业务补充说明')).toHaveValue('补齐商品规格');
  fireEvent.click(dialog.getByRole('button', { name: '提交补充' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenLastCalledWith(
      path,
      'POST',
      { expectedVersion: 5, supplementId: entries[0]?.id, answer: '补齐商品规格' },
      'query.view',
      expect.any(String),
    ),
  );
});

/**
 * 回执不明时即使取消弹窗并收到另一请求，也只能核对原始命令。
 */
it('核对上次提交沿用原请求、正文和防重编号', async () => {
  vi.mocked(api)
    .mockResolvedValueOnce(state)
    .mockResolvedValue({ ...state, version: 6, entries: [nextRequest] });
  vi.mocked(mutation).mockRejectedValueOnce(new Error()).mockResolvedValue({ version: 5 });
  const cache = mount();
  fireEvent.click(await screen.findByRole('button', { name: '回复补充请求' }));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.change(dialog.getByLabelText('业务补充说明'), { target: { value: '以闭店盘点为准' } });
  fireEvent.click(dialog.getByRole('button', { name: '提交补充' }));
  await dialog.findByRole('button', { name: '核对并重试' });
  fireEvent.click(dialog.getByRole('button', { name: /取\s*消/ }));

  // 核对入口展示上次提交的原文，不能借新请求的提示重放旧命令。
  await act(() => cache.invalidateQueries({ queryKey: ['feedback-supplement', 'answer-8'] }));
  await screen.findByText(nextRequest.prompt);
  fireEvent.click(screen.getByRole('button', { name: '核对上次提交' }));
  const retry = within(await screen.findByRole('dialog', { name: '核对上次提交' }));
  await waitFor(() => expect(retry.getByText(pending.prompt)).toBeVisible());
  expect(retry.getByLabelText('业务补充说明')).toHaveValue('以闭店盘点为准');
  expect(retry.getByLabelText('业务补充说明')).toBeDisabled();
  fireEvent.click(retry.getByRole('button', { name: '核对并重试' }));
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(2));
  expect(vi.mocked(mutation).mock.calls[1]).toEqual(vi.mocked(mutation).mock.calls[0]);
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  fireEvent.click(screen.getByRole('button', { name: '回复补充请求' }));
  const fresh = within(await screen.findByRole('dialog'));
  expect(fresh.getByLabelText('业务补充说明')).toHaveValue('');
  expect(fresh.getByRole('button', { name: '提交补充' })).toBeDisabled();
});

/**
 * 处置会结束已打开的回复表单，即使知识缺口仍可另行主动补充。
 */
it.each([
  ['WITHDRAWN', '补充请求已撤回'],
  ['UNAVAILABLE', '补充请求已结束'],
] as const)('等待结束后旧表单不能提交 %s', async (disposition, label) => {
  vi.mocked(api)
    .mockResolvedValueOnce(state)
    .mockResolvedValue({
      ...state,
      version: 5,
      status: 'IN_PROGRESS',
      entries: [
        {
          ...pending,
          disposition,
          dispositionReason: '内部处置记录',
          disposedAt: '2026-11-23T09:00:00Z',
        },
      ],
    });
  const cache = mount();
  fireEvent.click(await screen.findByRole('button', { name: '回复补充请求' }));
  const dialog = within(await screen.findByRole('dialog', { name: '补充业务说明' }));
  fireEvent.change(dialog.getByLabelText('业务补充说明'), { target: { value: '已填写旧草稿' } });
  await act(() => cache.invalidateQueries({ queryKey: ['feedback-supplement', 'answer-8'] }));
  await waitFor(() => expect(dialog.getByRole('button', { name: '提交补充' })).toBeDisabled());
  expect(dialog.getByLabelText('业务补充说明')).toHaveValue('已填写旧草稿');
  const history = within(screen.getByRole('list', { name: '补充记录' }));
  expect(history.getByText(label)).toBeVisible();
  expect(history.getByText('原补充要求')).toBeVisible();
  expect(history.getByText(pending.prompt)).toBeVisible();
  expect(screen.queryByText('内部处置记录')).not.toBeInTheDocument();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 有历史要求时，先呈现当前可回复的内容，再回看已结束请求。
 */
it('当前补充请求优先于已撤回的历史要求', async () => {
  vi.mocked(api).mockResolvedValue({
    ...state,
    entries: [
      {
        ...pending,
        id: 'follow-old',
        prompt: '请核对之前的仓库名称',
        disposition: 'WITHDRAWN',
        disposedAt: '2026-11-23T07:30:00Z',
      },
      pending,
    ],
  });
  mount();

  const history = within(await screen.findByRole('list', { name: '补充记录' }));
  const [current, withdrawn] = history.getAllByRole('listitem');
  expect(within(current).getByText(pending.prompt)).toBeVisible();
  expect(within(current).queryByText('原补充要求')).not.toBeInTheDocument();
  expect(within(withdrawn).getByText('补充请求已撤回')).toBeVisible();
  expect(within(withdrawn).getByText('原补充要求')).toBeVisible();
  expect(screen.getByRole('button', { name: '回复补充请求' })).toBeEnabled();
});
