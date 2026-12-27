import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useRef } from 'react';
import { api } from '../../shared/api';
import { pollHeaders } from '../../shared/polling';
import { useSession } from '../../shared/session';

// 保持可见页面的原有权限核对节奏，统计周期由权威范围校验决定。
const validationInterval = 4500;
const validationHeader = 'X-Overview-Validation';

/**
 * 报告与确认凭据共用同一个用户、筛选和分页缓存键。
 */
type Read<T> = {
  /** 当前统计范围内可展示的数据。 */
  data: T;
  /** 标识本次读取结果的可见版本。 */
  token: string | null;
};

/**
 * 继续显示已经核验的快照，只在需要重新统计时接收完整报告。
 */
export function useOverviewRead<T>(endpoint: string, search: string) {
  const { userId } = useSession();
  const client = useQueryClient();
  const force = useRef(false);
  const key = ['overview-read', userId, endpoint, search];
  const query = useQuery({
    queryKey: key,
    queryFn: async ({ signal }) => {
      const state = client.getQueryState<Read<T>>(key);
      // 一次权限或网络失败之后，从完整读取恢复，不继续发送旧快照凭据。
      const known = !force.current && state?.status !== 'error' ? state?.data : undefined;
      force.current = false;
      const response = { token: null as string | null };
      const data = await api<T | null>(endpoint + '?' + search, {
        signal,
        headers: {
          [validationHeader]: known?.token ?? '-',
          // 自动核对快照不刷新用户活动，主动刷新仍按完整读处理。
          ...(known ? pollHeaders : {}),
        },
        onHeaders: (headers) => {
          response.token = headers.get(validationHeader);
        },
      });
      if (data != null) {
        // 兼容未返回条件读取凭据的完整结果。
        return { data, token: response.token };
      }
      if (known?.token && response.token === known.token) {
        // 空业务数据只有在服务端确认了同一凭据时才代表既有结果仍可见。
        return known;
      }
      throw new Error('统计快照暂不可用，请重新读取');
    },
    select: (read) => read.data,
    retry: false,
    gcTime: 0,
    refetchInterval: validationInterval,
    refetchOnWindowFocus: 'always',
    refetchOnMount: 'always',
  });

  /**
   * 主动刷新跳过已有快照，使用实际新回包更新展示。
   */
  async function refresh() {
    force.current = true;
    try {
      return await query.refetch({ cancelRefetch: true });
    } finally {
      // 首次读取已经在途时不把手动标记带到下一轮定时复核。
      force.current = false;
    }
  }

  return { query, refresh };
}
