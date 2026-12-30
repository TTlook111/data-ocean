import { expect, it } from 'vitest';
import { workspaceParent } from '../../src/app/workspaceParent';

/**
 * 详情页签不进入上级列表，原筛选、办理结果和概览下钻位置各自保留。
 */
it('反馈详情切页签后按原入口返回队列或概览', () => {
  const location = {
    pathname: '/feedback/21',
    search: '?scope=ALL&tab=evidence&sourceId=17&pageNum=2',
    key: 'evidence-entry',
    state: {
      feedbackDetailKey: 'issue-entry',
      feedbackFromTitle: true,
      feedbackOverviewSearch: '?source=17&pageNum=3',
    },
  };
  expect(workspaceParent('/feedback/:id', location, [])).toMatchObject({
    url: '/feedback?scope=ALL&sourceId=17&pageNum=2',
    state: { feedbackFocus: '21', feedbackDetailKey: 'issue-entry', feedbackFromTitle: true },
  });
  expect(workspaceParent('/feedback/:id', location, ['feedback-dashboard.view'])).toMatchObject({
    url: '/feedback-dashboard?source=17&pageNum=3',
  });
});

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

/**
 * 概览下钻带回原来的统计期间，权限撤回时退到业务列表，不复用受限入口。
 */
it.each([
  ['governance', 'governance', '表治理'],
  ['knowledge', 'knowledge', '文档修订'],
  ['releases', 'knowledge', '发布任务'],
])('从 %s 详情返回时重新核对概览权限', (module, overview, current) => {
  const route = '/' + module;
  const search = '?source=2&period=30';
  const location = {
    pathname: route + '/9',
    search: '?source=2',
    state: { [overview + 'OverviewSearch']: search },
  };
  expect(workspaceParent(route + '/:id', location, [overview + '-dashboard.view'])).toMatchObject({
    current,
    url: '/' + overview + '-dashboard' + search,
  });
  expect(workspaceParent(route + '/:id', location, [])?.url).toBe(route + '?source=2');
});

/**
 * 文档修订可以来自发布列表、任务或生效版本，返回时不能将三个入口混用。
 */
it.each([
  [{}, '/releases', 'releaseFocus'],
  [{ taskId: '7' }, '/releases/7', 'releaseFocus'],
  [{ version: { bindingId: '8', origin: null } }, '/releases/versions/8', 'effectiveVersionFocus'],
] as const)('从文档修订回到原发布入口 %s', (origin, path, focusKey) => {
  const search = '?source=2&pageNum=3';
  const location = {
    pathname: '/knowledge/9',
    search: '?source=2',
    state: { releaseReturn: { ...origin, search, focus: 'revision-9' } },
  };
  expect(workspaceParent('/knowledge/:id', location, ['releases.view'])).toMatchObject({
    url: path + search,
    state: { [focusKey]: 'revision-9' },
  });
  expect(workspaceParent('/knowledge/:id', location, [])?.url).toBe('/knowledge?source=2');
});

/**
 * 从正文或恢复验证返回版本详情，再回到来源任务。直接访问则回到生效列表。
 */
it.each(['read', 'recovery'])('生效版本的 %s 子页保留上游任务定位', (param) => {
  const route = '/releases/versions/:id';
  const location = {
    pathname: '/releases/versions/8',
    search: '?source=2',
    state: { publishedVersionReturn: { taskId: '7', search: '?source=2&pageNum=3' } },
  };
  const child = { ...location, search: location.search + '&' + param + '=1' };
  expect(workspaceParent(route, child, [])).toMatchObject({
    url: '/releases/versions/8?source=2',
    state: location.state,
  });
  expect(workspaceParent(route, location, [])?.url).toBe('/releases/7?source=2&pageNum=3');
  expect(workspaceParent(route, { ...location, state: null }, [])).toMatchObject({
    url: '/releases?source=2&tab=active',
    state: { effectiveVersionFocus: 'release-version-8' },
  });
});

/**
 * 题单返回只移除详情专用条件，保留列表分页及原标准题的焦点。
 */
it.each(['new', '9'])('从标准题 %s 返回列表保留原页码', (testId) => {
  const location = {
    pathname: '/test-cases',
    search: '?pageNum=2&queuePageNum=4&testId=' + testId,
    state: null,
  };
  expect(workspaceParent('/test-cases', location, [])).toMatchObject({
    url: '/test-cases?pageNum=2',
    state: { focusTest: testId },
  });
});
