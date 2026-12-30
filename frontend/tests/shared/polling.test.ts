import { QueryClient } from '@tanstack/react-query';
import { expect, it, vi } from 'vitest';
import { api } from '../../src/shared/api';
import { pollingRead } from '../../src/shared/polling';

// 保留真实的查询缓存和任务切换，只替换网络调用。
vi.mock('../../src/shared/api', () => ({ api: vi.fn() }));

/**
 * 第一次加载、同任务轮询和切换任务分别核对活动标记。
 */
it('只有已经加载过的任务读取会放弃续期', async () => {
  const client = new QueryClient();
  vi.mocked(api).mockResolvedValue(null);
  /**
   * 按任务编号读取回执，验证轮询状态只属于当前查询键。
   */
  const load = (id: number) =>
    client.fetchQuery({ queryKey: ['task', id], queryFn: pollingRead('/tasks/' + id) });
  await load(1);
  await load(1);
  await load(2);
  expect(vi.mocked(api).mock.calls).toEqual([
    ['/tasks/1'],
    ['/tasks/1', { headers: { 'X-DataOcean-Poll': '1' } }],
    ['/tasks/2'],
  ]);
  client.clear();
});
