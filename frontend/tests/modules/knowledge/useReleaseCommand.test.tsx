import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { useReleaseCommand } from '../../../src/modules/knowledge/useReleaseCommand';

/**
 * 只替换网络边界，保留 React 调度、实际命令缓存和确认流程。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 同一测试进程的其他页面不应继承本组命令。
 */
afterEach(() => {
  for (const key of ['test-a', 'test-b']) sessionStorage.removeItem(key);
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});

/**
 * 模拟路由保留组件但工作对象发生切换的场景。
 */
function openCommand() {
  const client = new QueryClient();
  const committed = vi.fn(async (_id: string) => undefined);
  const conflict = vi.fn();
  const beforeWrite = vi.fn();
  const view = renderHook(
    ({ key }) =>
      useReleaseCommand({
        key,
        path: '/versions/' + key,
        operationCode: 'versions.pause',
        parse: (raw) =>
          'reason' in raw && typeof raw.reason === 'string' ? { reason: raw.reason } : undefined,
        committed,
        conflict,
        beforeWrite,
      }),
    {
      initialProps: { key: 'test-a' },
      wrapper: ({ children }: { children: ReactNode }) => (
        <QueryClientProvider client={client}>{children}</QueryClientProvider>
      ),
    },
  );
  return { ...view, committed, conflict, beforeWrite };
}

/**
 * 两次提交在 React 下一次渲染前完成时也只能创建一个防重号。
 */
it('同一次交互触发的重复提交只写一次', async () => {
  vi.mocked(mutation).mockResolvedValue({ targetId: '21' });
  const { result, committed, beforeWrite } = openCommand();
  act(() => {
    result.current.submit({ reason: '核实现场' });
    result.current.submit({ reason: '核实现场' });
  });
  await waitFor(() => expect(committed).toHaveBeenCalledWith('21'));
  expect(mutation).toHaveBeenCalledTimes(1);
  expect(beforeWrite).toHaveBeenCalledTimes(1);
  expect(sessionStorage.getItem('test-a')).toBeNull();
});

/**
 * 网络交付不明时，先只读核对，查无记录才可显式重送同一编号和输入。
 */
it('刷新后保留原始命令，明确查无记录再重试', async () => {
  vi.mocked(mutation)
    .mockRejectedValueOnce(new Error('响应中断'))
    .mockResolvedValueOnce({ targetId: '23' });
  const first = openCommand();
  act(() => first.result.current.submit({ reason: '核实现场' }));
  await waitFor(() => expect(first.result.current.note).toBe('响应中断'));
  const command = first.result.current.pending!.command;
  first.unmount();
  const { result, committed } = openCommand();
  expect(result.current.action).toBe('核实原提交');
  vi.mocked(api)
    .mockResolvedValueOnce({ state: 'PENDING', target: null })
    .mockRejectedValueOnce(new ApiError(404001, '未找到'));
  act(() => result.current.resolve());
  await waitFor(() =>
    expect(api).toHaveBeenCalledWith('/commands/' + command + '?operationCode=versions.pause'),
  );
  await waitFor(() => expect(result.current.busy).toBe(false));
  expect(mutation).toHaveBeenCalledTimes(1);
  act(() => result.current.resolve());
  await waitFor(() => expect(result.current.action).toBe('重试原提交'));
  act(() => result.current.resolve());
  await waitFor(() => expect(committed).toHaveBeenCalledWith('23'));
  expect(mutation).toHaveBeenLastCalledWith(
    '/versions/test-a',
    'POST',
    { reason: '核实现场' },
    'versions.pause',
    command,
  );
  expect(sessionStorage.getItem('test-a')).toBeNull();
});

/**
 * 对象变化后绝不将上一份资料的暂停原因或命令带到新版本。
 */
it('切换版本只读取该版本独立的未决命令', async () => {
  sessionStorage.setItem('test-a', JSON.stringify({ command: 'a', body: { reason: '理由甲' } }));
  sessionStorage.setItem('test-b', JSON.stringify({ command: 'b', body: { reason: '理由乙' } }));
  const { result, rerender, committed } = openCommand();
  expect(result.current.pending?.command).toBe('a');
  rerender({ key: 'test-b' });
  expect(result.current.pending?.body.reason).toBe('理由乙');
  vi.mocked(api).mockResolvedValue({ state: 'COMMITTED', target: { id: '24' } });
  act(() => result.current.resolve());
  await waitFor(() => expect(committed).toHaveBeenCalledWith('24'));
  expect(api).toHaveBeenCalledWith('/commands/b?operationCode=versions.pause');
  expect(sessionStorage.getItem('test-a')).toContain('理由甲');
  expect(sessionStorage.getItem('test-b')).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 前一版本的响应在切换后返回时，不得清掉另一版本的待核实提交。
 */
it('旧版本迟到的成功回执不关闭当前操作', async () => {
  let complete!: (result: { targetId: string }) => void;
  const response = new Promise<{ targetId: string }>((resolve) => {
    complete = resolve;
  });
  vi.mocked(mutation).mockReturnValueOnce(response);
  sessionStorage.setItem('test-b', JSON.stringify({ command: 'b', body: { reason: '理由乙' } }));
  const { result, rerender, committed } = openCommand();
  act(() => result.current.submit({ reason: '理由甲' }));
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(1));
  rerender({ key: 'test-b' });
  await act(async () => {
    complete({ targetId: 'a' });
    await response;
  });
  expect(result.current.pending?.command).toBe('b');
  expect(sessionStorage.getItem('test-b')).toContain('理由乙');
  expect(committed).not.toHaveBeenCalled();
});

/**
 * 明确冲突可以重新核对，结果未知和服务端故障必须保留原命令。
 */
it.each([409001, 409004, 500001, 403003])(
  '提交返回业务码 %i 时区分冲突和未知状态',
  async (code) => {
    vi.mocked(mutation).mockRejectedValue(new ApiError(code, '操作未完成'));
    const { result, conflict } = openCommand();
    act(() => result.current.submit({ reason: '核实现场' }));
    await waitFor(() => expect(result.current.note).toBe('操作未完成'));
    expect(Boolean(result.current.pending)).toBe(code === 409004 || code >= 500000);
    expect(conflict).toHaveBeenCalledTimes(code === 409001 ? 1 : 0);
  },
);
