import type { Page } from './contracts';
import { api } from './api';

/**
 * 本地多选需要完整的名称和版本。按服务端分页读取，同一批读取遇到目录变动时不交付残缺选项。
 */
export async function optionPages<
  T extends {
    /** 候选项的稳定编号，跨页按此检查重复和缺失。 */
    id: string;
  },
>(path: string, signal: AbortSignal) {
  const byId = new Map<string, T>();
  const separator = path.includes('?') ? '&' : '?';
  let total: number | undefined;
  for (let pageNum = 1; ; pageNum++) {
    // 依次读取，保留服务端排序和原有的权限、来源与状态范围。
    const page = await api<Page<T>>(`${path}${separator}pageSize=100&pageNum=${pageNum}`, {
      signal,
    });
    total ??= page.total;
    for (const item of page.items) {
      // 页边界漂移时不能用重复项抵消缺失项。
      byId.set(item.id, item);
    }
    if (
      page.pageNum !== pageNum ||
      page.pageSize < 1 ||
      page.total !== total ||
      byId.size !== Math.min(pageNum * page.pageSize, total)
    ) {
      // 被校正到前页、重复或数量异常均需重新核对。
      throw new Error('候选列表已变化，请重新加载');
    }
    if (byId.size === page.total) return [...byId.values()];
  }
}
