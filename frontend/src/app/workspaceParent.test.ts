import { expect, it } from 'vitest';
import { workspaceParent } from './workspaceParent';

/**
 * 空值和重复来源回到列表时仍须由用户重选，不得丢掉空值或只保留第一个编号。
 */
it.each([
  ['/knowledge/:id', '/knowledge/new', '?source=1&source=2', '/knowledge?source=1&source=2'],
  ['/knowledge/plans/:id', '/knowledge/plans/new', '?source=', '/knowledge?source='],
  ['/releases/:id', '/releases/7', '?source=&pageNum=2', '/releases?source=&pageNum=2'],
])('从 %s 返回保留来源歧义', (route, pathname, search, expected) => {
  const parent = workspaceParent(route, { pathname, search, state: null }, []);
  expect(parent?.url).toBe(expected);
});
