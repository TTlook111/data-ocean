import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook, waitFor } from '@testing-library/react';
import type { PropsWithChildren } from 'react';
import { afterEach, expect, it, vi } from 'vitest';
import { useOverviewRead } from '../../../src/modules/overview/useOverviewRead';

vi.mock('../../../src/shared/session', () => ({
  useSession: () => ({ userId: 'overview-reader' }),
}));

const header = 'X-Overview-Validation';

/**
 * 构造真实请求解析器使用的业务信封和快照确认凭据。
 */
function response(data: unknown, token: string, status = 200) {
  return new Response(
    JSON.stringify({ code: status === 200 ? 200 : 403003, message: 'test', data }),
    {
      status,
      headers: { [header]: token, 'Content-Type': 'application/json' },
    },
  );
}

/**
 * 为每次测试创建隔离的 TanStack 查询状态。
 */
function open() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });

  /**
   * 加载当前挂载测试独立的会话与统计缓存。
   */
  function Wrapper({ children }: PropsWithChildren) {
    return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  }

  return renderHook(
    () =>
      useOverviewRead<{
        /** 验证上一次查询结果是否仍被错误展示的计数。 */
        count: number;
      }>('/dashboard/overview', 'period=30'),
    {
      wrapper: Wrapper,
    },
  );
}

/**
 * 检查真实发出的快照协议请求头。
 */
function readToken(request: RequestInit | undefined) {
  return new Headers(request?.headers).get(header);
}

/**
 * 本轮快照请求结束后还原全局网络接口。
 */
afterEach(() => {
  // 测试不得污染其他接口组件的网络适配。
  vi.unstubAllGlobals();
});

/**
 * 区分携带历史快照的回读与用户主动刷新的完整请求。
 */
it('沿用已确认的快照，并在手动刷新时发起完整读取', async () => {
  const fetch = vi
    .fn<typeof globalThis.fetch>()
    .mockResolvedValueOnce(response({ count: 14 }, 'first'))
    .mockResolvedValueOnce(response(null, 'first'))
    .mockResolvedValueOnce(response({ count: 15 }, 'second'));
  vi.stubGlobal('fetch', fetch);
  const { result } = open();
  await waitFor(() => expect(result.current.query.data?.count).toBe(14));

  await act(async () => {
    await result.current.query.refetch();
  });
  expect(readToken(fetch.mock.calls[1][1])).toBe('first');
  expect(result.current.query.data?.count).toBe(14);

  await act(async () => {
    await result.current.refresh();
  });
  expect(readToken(fetch.mock.calls[2][1])).toBe('-');
  await waitFor(() => expect(result.current.query.data?.count).toBe(15));
});

/**
 * 快照被服务端拒绝后，下一次请求必须重新获取有效数据。
 */
it('拒绝的快照不能用于后续条件回读', async () => {
  const fetch = vi
    .fn<typeof globalThis.fetch>()
    .mockResolvedValueOnce(response({ count: 14 }, 'first'))
    .mockResolvedValueOnce(response(null, 'first', 403))
    .mockResolvedValueOnce(response({ count: 10 }, 'narrowed'));
  vi.stubGlobal('fetch', fetch);
  const { result } = open();
  await waitFor(() => expect(result.current.query.data?.count).toBe(14));

  await act(async () => {
    const denied = await result.current.query.refetch();
    expect(denied.isError).toBe(true);
  });
  await act(async () => {
    await result.current.query.refetch();
  });
  expect(readToken(fetch.mock.calls[2][1])).toBe('-');
  await waitFor(() => expect(result.current.query.data?.count).toBe(10));
});
