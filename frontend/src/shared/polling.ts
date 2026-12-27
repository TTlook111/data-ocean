import type { QueryFunctionContext } from '@tanstack/react-query';
import { api } from './api';

/** 仅放弃空闲续期，所有响应仍受原会话、权限和版本约束。 */
export const pollHeaders = { 'X-DataOcean-Poll': '1' };

/**
 * 首次打开按实际读取处理，同一份已加载数据的后续状态核对不延长会话。
 * 使用查询自身的键，切换来源或任务时不会沿用前一个对象的轮询状态。
 */
export function pollingRead<T>(path: string) {
  return ({ client, queryKey }: QueryFunctionContext) =>
    client.getQueryData(queryKey) === undefined
      ? api<T>(path)
      : api<T>(path, { headers: pollHeaders });
}
