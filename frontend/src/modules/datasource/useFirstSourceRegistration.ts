import { useQuery } from '@tanstack/react-query';
import { api } from '../../shared/api';
import { allowed } from '../../shared/session';
import type { Page, Session } from '../../shared/contracts';
import type { SourceSummary } from './types';

/**
 * 本人的可见来源为空时，只有能进入管理页并新增来源的账号才核对全站接入总数。
 */
export function useFirstSourceRegistration(session: Session, enabled = true) {
  const registry = useQuery({
    queryKey: ['datasources', 'pageSize=1'],
    queryFn: ({ signal }) => api<Page<SourceSummary>>('/datasources?pageSize=1', { signal }),
    select: (page) => page.total,
    enabled: enabled && allowed(session, 'sources.view') && allowed(session, 'sources.create'),
    networkMode: 'always',
    retry: false,
  });
  // 本次进入页面尚在核对时，缓存里的零条记录不能直接作为新增入口的依据。
  const checking = registry.isEnabled && registry.isFetching && !registry.isFetchedAfterMount;
  const firstSource = registry.isEnabled && !checking && registry.isSuccess && registry.data === 0;
  return { registry, checking, firstSource };
}
