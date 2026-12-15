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

/**
 * 查看对象结构或治理后返回目录，仍须区分当前快照和原任务快照。
 */
it.each(['/catalog', '/governance'])('从 %s 详情返回目录保留原采集任务和对象定位', (path) => {
  const catalogTask = { search: '?source=1&pageNum=2&task=73', snapshotId: '4' };
  const catalogSearch = '?source=1&objectKeyword=goods';
  const parent = workspaceParent(
    path + '/:id',
    {
      pathname: path + '/29',
      search: path === '/catalog' ? catalogSearch + '&snapshotId=5' : '?source=1',
      state: { catalogTask, catalogRow: '86', catalogSearch },
    },
    ['catalog.view', 'collections.view'],
  );
  expect(parent?.url).toBe('/catalog' + catalogSearch);
  expect(parent?.state).toEqual({ catalogReturnTo: '86', catalogTask });
});
