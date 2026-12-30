import { QueryClient } from '@tanstack/react-query';
import { expect, it, vi } from 'vitest';
import { api } from '../../../src/shared/api';
import {
  refreshWorkbench,
  TURN_UNVERIFIED,
  turnKey,
  type ReadWindow,
} from '../../../src/modules/query/workbenchRefresh';

vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

/**
 * 使用真实的查询缓存覆盖迟到回读、单轮收权以及恢复时的重新加载。
 */
function setup() {
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const windowRef: {
    /** 测试当前可见的轮次窗口。 */
    current: ReadWindow | null;
  } = {
    current: { source: '1', conversation: 'conv', ids: ['a', 'b'], explaining: false },
  };
  const body = {
    result: { rows: [['4']] },
    explanation: { text: '4 种' },
    evidence: { title: '口径' },
    sql: 'SELECT ...',
    answerRef: { answerId: 'a' },
    readVersion: 'v1',
  };
  for (const id of ['a', 'b']) cache.setQueryData(turnKey('1', id), { ...body, id });
  /**
   * 按轮次指定回读版本、结果有效性和 SQL 可见性。
   */
  const check = (id: string, readVersion = 'v1', liveResult = true, sqlVisible = true) => ({
    id,
    readVersion,
    liveResult,
    sqlVisible,
  });
  /**
   * 以当前可见轮次执行一次刷新，保留上一次请求写入的缓存。
   */
  const run = () => refreshWorkbench(cache, windowRef, new AbortController().signal);
  return { cache, windowRef, body, check, run };
}

/**
 * 同一窗口只发一次只读请求，无变化的快照保持原对象，未返回的轮次撤下。
 */
it('合并核权，撤权后的迟到详情不能恢复旧答案', async () => {
  const { cache, check, run } = setup();
  const untouched = cache.getQueryData(turnKey('1', 'a'));
  let resolve!: (value: unknown) => void;
  const late = cache
    .fetchQuery({
      queryKey: turnKey('1', 'b'),
      queryFn: () =>
        new Promise((r) => {
          resolve = r;
        }),
    })
    .catch(() => null);
  vi.mocked(api).mockResolvedValue({ sources: [{ id: '1', name: '库存' }], turns: [check('a')] });
  await run();
  expect(vi.mocked(api).mock.calls).toHaveLength(1);
  expect(vi.mocked(api).mock.calls[0][0]).toContain('ids=a%2Cb');
  expect(vi.mocked(api).mock.calls[0][1]?.headers?.['X-Query-Read-Versions']).toBe('v1,v1');
  expect(cache.getQueryData(turnKey('1', 'a'))).toBe(untouched);
  expect(cache.getQueryData(turnKey('1', 'b'))).toBeNull();
  resolve({ result: { rows: [['旧数据']] } });
  await late;
  expect(cache.getQueryData(turnKey('1', 'b'))).toBeNull();
  cache.clear();
});

/**
 * 字段或结果失效先收起旧内容，详情未返回时也不能继续导出或展开旧 SQL。
 */
it('区分仅收回 SQL 和整份结果到期', async () => {
  const { cache, check, run, body } = setup();
  vi.mocked(api).mockResolvedValue({
    sources: [{ id: '1', name: '库存' }],
    turns: [check('a', 'v2', true, false), check('b', 'v3', false, false)],
  });
  await run();
  expect(cache.getQueryData(turnKey('1', 'a'))).toMatchObject({ sql: null, result: body.result });
  expect(cache.getQueryData(turnKey('1', 'b'))).toMatchObject({
    sql: null,
    result: null,
    evidence: null,
    explanation: null,
    answerRef: null,
  });
  expect(cache.getQueryState(turnKey('1', 'a'))?.isInvalidated).toBe(true);
  cache.clear();
});

/**
 * 切换会话后迟到的旧核对不能清理新窗口；当前核对失败必须撤下缓存。
 */
it('隔离迟到的旧窗口回包，当前校验失败后重新取数', async () => {
  const { cache, windowRef, check, run } = setup();
  let resolve!: (value: unknown) => void;
  vi.mocked(api).mockImplementationOnce(
    () =>
      new Promise((r) => {
        resolve = r;
      }),
  );
  const pending = run();
  const old = windowRef.current!;
  windowRef.current = { ...old, conversation: 'other', ids: ['b'] };
  resolve({ sources: [], turns: [] });
  await pending;
  expect(cache.getQueryData(turnKey('1', 'b'))).not.toBeNull();
  vi.mocked(api).mockResolvedValueOnce({ sources: [] });
  await expect(run()).rejects.toThrow('无法核对');
  expect(cache.getQueryData(turnKey('1', 'b'))).toBe(TURN_UNVERIFIED);
  vi.mocked(api).mockResolvedValueOnce({
    sources: [{ id: '1', name: '库存' }],
    turns: [check('b')],
  });
  await run();
  expect(cache.getQueryState(turnKey('1', 'b'))?.isInvalidated).toBe(true);
  cache.clear();
});
