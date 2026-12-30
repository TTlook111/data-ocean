import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { Route, Routes, useLocation, useNavigate } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { GovernancePage } from '../../../src/modules/governance/GovernancePage';
import { KnowledgePage } from '../../../src/modules/knowledge/KnowledgePage';
import { KnowledgeReleasePage } from '../../../src/modules/knowledge/KnowledgeReleasePage';
import { KnowledgeTestPage } from '../../../src/modules/knowledge/KnowledgeTestPage';
import { BusinessNotesPage } from '../../../src/modules/datasource/BusinessNotesPage';
import { CatalogPage } from '../../../src/modules/datasource/CatalogPage';
import { CollectionPage } from '../../../src/modules/datasource/CollectionPage';
import {
  StandaloneStructureChangePage,
  StructureChanges,
} from '../../../src/modules/datasource/StructureChangePage';

/**
 * 访问丢失只回看原成功结构，查看异常依据仍取决于变化阅读权限。
 */
it.each([true, false])('访问丢失目录项按权限定位原结构和变化，变化可见 %s', async (canRead) => {
  const item = {
    objectId: '29',
    observationId: '86',
    snapshotId: '18',
    qualifiedName: '旧仓',
    objectType: 'TABLE',
    catalogStates: ['ACCESS_LOST'],
    changeId: '5',
  };
  vi.mocked(api).mockImplementation(async (path) => {
    // 已有治理资格也不能把丢失对象当作当前可读对象。
    if (path.startsWith('/datasources/options'))
      return [{ id: '1', name: '测试源', type: 'MYSQL', version: 1, lifecycle: 'ENABLED' }];
    return {
      page: { items: [item], total: 1, pageNum: 1, pageSize: 10 },
      currentSnapshotId: '19',
      readableObjectCount: 0,
    };
  });
  renderPage(
    <>
      <HistoryControls />
      <CatalogPage />
    </>,
    '/catalog?source=1',
    ['catalog.view', 'governance.view', ...(canRead ? ['collections.view'] : [])],
  );
  const original = await screen.findByText('查看原结构');
  expect(screen.getByText('访问丢失')).toBeVisible();
  expect(screen.queryByText('治理')).toBeNull();
  if (canRead) {
    // 变化号定位原核实详情，不按名称猜测。
    fireEvent.click(screen.getByText('查看变化'));
    expect(screen.getByLabelText('当前查询')).toHaveTextContent('tab=changes&change=5');
  } else {
    // 仅有目录权限仍可读取当次成功快照。
    expect(screen.queryByText('查看变化')).toBeNull();
    fireEvent.click(original);
    expect(screen.getByLabelText('当前查询')).toHaveTextContent('snapshotId=18');
  }
});

/**
 * 保留正式 URL 编码和导航，只替换数据请求。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 对共用来源入口提供相同选项及空列表，目录和治理使用快照内的分页结构。
 */
beforeEach(() => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/datasources/options')) {
      // 同一数据源内切换历史，避免依赖组件切源重建。
      return [{ id: '1', name: '测试源', type: 'MYSQL', version: 1, lifecycle: 'ENABLED' }];
    }
    const page = { items: [], total: 0, pageNum: 1, pageSize: 10 };
    return path.includes('/catalog?') || path.includes('/objects?')
      ? { page, currentSnapshotId: '2' }
      : page;
  });
});

/**
 * 后台布局提供唯一主区域，知识库各页只渲染工作区内容。
 */
it.each([
  ['/knowledge', <KnowledgePage />],
  ['/test-cases', <KnowledgeTestPage />],
  ['/releases', <KnowledgeReleasePage />],
] as const)('%s 不嵌套主内容区域', async (path, page) => {
  renderPage(<main>{page}</main>, path + '?source=1', [
    'knowledge.view',
    'test-cases.view',
    'releases.view',
  ]);
  await screen.findByText('测试源');
  expect(screen.getAllByRole('main')).toHaveLength(1);
});

/**
 * 删除与恢复没有输入步骤，取消只能退回原列表，不能提交状态变更。
 */
it.each([
  ['删除', 'ACTIVE', 'delete'],
  ['恢复', 'WITHDRAWN', 'restore'],
  ['撤下', 'ACTIVE', 'withdraw'],
])('业务说明%s操作核对文案和取消路径', async (action, state, operation) => {
  /**
   * 模拟已核验的状态预览，永久删除时保留服务端警告。
   */
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/datasources/options'))
      return [{ id: '1', name: '测试源', lifecycle: 'ENABLED' }];
    if (path.endsWith('/state-preview')) {
      // 仅返回当前操作对应的变更。
      return {
        changes: [{ field: 'state', label: '说明状态', before: state, after: action }],
        affected: [],
        warnings: operation === 'delete' ? ['将永久删除正文及附件。'] : [],
      };
    }
    return {
      items: [{ id: '7', title: '库存口径', state, version: 1, revision: 1 }],
      total: 1,
      pageNum: 1,
      pageSize: 10,
    };
  });
  renderPage(<BusinessNotesPage />, '/business-notes?source=1', [
    'business-notes.view',
    'business-notes.' + operation,
  ]);
  fireEvent.click(await screen.findByRole('button', { name: action }));
  if (action === '撤下') {
    // 撤下先填原因，返回后仍可修订原内容。
    fireEvent.change(within(await screen.findByRole('dialog')).getByRole('textbox'), {
      target: { value: '口径变化' },
    });
    fireEvent.click(screen.getByText('核对影响'));
  }
  const confirm = await screen.findByRole('button', { name: '确认' + action + '业务说明' });
  const dialog = within(confirm.closest<HTMLElement>('[role="dialog"]')!);
  await waitFor(() => expect(dialog.getByText(action + '后')).toBeVisible());
  expect(dialog.queryByText('保存后')).toBeNull();
  if (action === '删除') expect(dialog.getByText('将永久删除正文及附件。')).toBeVisible();
  fireEvent.click(dialog.getByText(action === '撤下' ? '返回修改' : '取消'));
  if (action === '撤下') {
    // 回到可编辑的撤下原因。
    await waitFor(() => expect(screen.getByDisplayValue('口径变化')).toBeVisible());
  } else {
    // 无前置表单的操作直接关闭。
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  }
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 截断只影响展示，业务用途和采集编号都保留原文，采集编号仍可打开任务。
 */
it.each(['业务用途', '采集编号'])('%s 截断后键盘聚焦可读全文', async (field) => {
  const governance = field === '业务用途';
  const text = governance ? '按门店、商品和日期核对库存与销量 <零售>' : '2129957212345678901';
  const task = {
    taskId: '73',
    taskNo: text,
    sourceId: '1',
    state: 'SUCCEEDED',
    triggerKind: 'SCHEDULED',
    actor: { name: '系统' },
    content: { snapshotId: '4', collectedObjectCount: 5, analysis: 'NO_CHANGE' },
  };
  vi.mocked(api).mockImplementation(async (path) => {
    // 用同一来源的摘要验证列表，不额外请求全文。
    if (path.startsWith('/datasources/options'))
      return [{ id: '1', name: '测试源', lifecycle: 'ENABLED' }];
    if (path === '/collection-tasks/73') return task;
    if (path.includes('/objects?')) {
      const row = {
        observationId: '1',
        qualifiedName: 'retail.goods',
        purpose: text,
        pendingKinds: [],
        pendingImpacts: [],
        progress: 'COMPLETE',
        confirmedCount: 1,
        totalCount: 1,
      };
      // 一起返回未截断的短用途，核对键盘不必逐格停留。
      const short = {
        ...row,
        observationId: '2',
        qualifiedName: 'retail.store',
        purpose: '门店概况',
      };
      return {
        currentSnapshotId: '4',
        page: { items: [row, short], total: 2, pageNum: 1, pageSize: 10 },
      };
    }
    if (path.startsWith('/datasources/1/collections?'))
      return { items: [task], total: 1, pageNum: 1, pageSize: 10 };
    return { items: [], total: 0, pageNum: 1, pageSize: 10 };
  });
  // jsdom 不进行排版，只让目标文本进入溢出分支，实际列宽由桌面浏览器验证。
  const width = vi.spyOn(HTMLElement.prototype, 'scrollWidth', 'get').mockImplementation(function (
    this: HTMLElement,
  ) {
    return this.textContent === text ? 300 : 0;
  });
  try {
    renderPage(
      governance ? <GovernancePage /> : <CollectionPage />,
      governance ? '/governance?source=1' : '/collections?source=1',
      ['governance.view', 'collections.view'],
    );
    const target = governance
      ? await screen.findByText(text)
      : await screen.findByRole('button', { name: text });
    await waitFor(() => expect(target.tabIndex).toBe(0));
    expect(target).not.toHaveAttribute('title');
    fireEvent.focus(target);
    expect(await screen.findByRole('tooltip')).toHaveTextContent(text);
    fireEvent.blur(target);
    if (governance) {
      // 短用途没有额外的聚焦入口。
      expect(screen.getByText('门店概况')).not.toHaveAttribute('tabindex');
    } else {
      // 提示不能替代原编号按钮或改变详情定位。
      fireEvent.click(target);
      await waitFor(() => expect(screen.getByRole('dialog')).toHaveTextContent(text));
    }
  } finally {
    // 还原其他表格用例的默认测量结果。
    width.mockRestore();
  }
});

/**
 * 通过同一内存路由模拟浏览器历史与只改变页码的导航。
 */
function HistoryControls() {
  const navigate = useNavigate();
  const { search } = useLocation();
  return (
    <>
      {/* 保留页面实例，核对已应用条件与尚未提交的草稿。 */}
      <button onClick={() => navigate(-1)}>后退</button>
      <button onClick={() => navigate(1)}>前进</button>
      <button onClick={() => navigate(search + '&pageNum=2')}>切页</button>
      <output aria-label="当前查询">{decodeURIComponent(search)}</output>
    </>
  );
}

/**
 * 任务和资料可以按独立编号读回，但其真实来源必须与当前工作区一致。
 */
it.each([
  ['/collections?source=1&task=7', <CollectionPage />, '采集任务'],
  ['/business-notes?source=1&detail=7', <BusinessNotesPage />, '业务说明'],
  ['/business-notes?source=1&edit=7', <BusinessNotesPage />, '业务说明'],
] as const)('阻断与当前来源不符的记录 %s', async (path, page, name) => {
  const other = { id: '7', sourceId: '2', sourceName: '另一来源' };
  vi.mocked(api).mockImplementation(async (url) => {
    // 两个源都在范围内，检查针对当前记录与地址的一致性。
    if (url.startsWith('/datasources/options'))
      return [
        { id: '1', name: '测试源', lifecycle: 'ENABLED' },
        { id: '2', name: '另一来源', lifecycle: 'ENABLED' },
      ];
    if (url === '/collection-tasks/7') {
      // 成功任务原本能进入其所属源的目录。
      return {
        ...other,
        taskId: '7',
        taskNo: '其他源记录',
        state: 'SUCCEEDED',
        actor: { name: '测试' },
      };
    }
    if (url === '/business-notes/7') {
      // 可编辑资料的正文也不能在另一个源下打开。
      return {
        note: other,
        content: { title: '其他源记录', body: '正文', attachments: [], revision: 1 },
        revisions: [1],
      };
    }
    return { items: [], total: 0, pageNum: 1, pageSize: 10 };
  });
  renderPage(page, path, [
    'catalog.view',
    'collections.view',
    'business-notes.view',
    'business-notes.replace',
  ]);
  // 弹窗挂载后再核对可见状态，避免把动画期间的隐藏节点当成提示。
  await waitFor(() => expect(screen.getByText('该' + name + '不属于当前数据源')).toBeVisible());
  expect(screen.queryByText('其他源记录')).toBeNull();
  expect(screen.queryByText('查看当前目录')).toBeNull();
  expect(screen.queryByLabelText('业务说明 · 另一来源')).toBeNull();
});

/**
 * 任务与快照使用不同编号，往返要恢复原任务，目录则始终按当前成功快照展示。
 */
it.each([
  ['4', '后退'],
  ['4', '返回原任务'],
  ['5', '返回原任务'],
])('从快照 %s 查看当前目录后通过「%s」恢复详情与列表', async (snapshotId, action) => {
  const task = {
    taskId: '73',
    taskNo: 'COL-073',
    sourceId: '1',
    state: 'SUCCEEDED',
    triggerKind: 'SCHEDULED',
    actor: { name: '系统' },
    content: { snapshotId, collectedObjectCount: 5, analysis: 'NO_CHANGE' },
  };
  vi.mocked(api).mockImplementation(async (path) => {
    // 同源的任务详情和目录分别回读，目录请求不能按任务快照过滤。
    if (path.startsWith('/datasources/options')) {
      // 任务和目录均选择相同的可用数据源。
      return [{ id: '1', name: '零售演示', lifecycle: 'ENABLED' }];
    }
    if (path === '/collection-tasks/73') return task;
    if (path === '/datasources/1/collections' + search) {
      // 仅在原查询第二页提供这条记录。
      return { items: [task], pageNum: 2, pageSize: 10, total: 11 };
    }
    if (path.startsWith('/datasources/1/catalog?') && !path.includes('snapshotId=')) {
      // 目录版本与单行可能不同，访问丢失对象保留上次读取的快照。
      const item = {
        observationId: '90',
        qualifiedName: 'retail.goods',
        objectType: 'TABLE',
        catalogStates: ['ACCESS_LOST'],
        snapshotId: '4',
      };
      return {
        currentSnapshotId: '5',
        page: { items: [item], total: 1, pageNum: 1, pageSize: 10 },
      };
    }
    throw new Error('未预期的请求 ' + path);
  });
  const search = '?source=1&taskNoKeyword=COL&pageNum=2&pageSize=10';
  renderPage(
    <>
      {/* 页面切换时卸载原列表，模拟正式路由的浏览器历史。 */}
      <HistoryControls />
      <Routes>
        <Route path="/collections" element={<CollectionPage />} />
        <Route path="/catalog" element={<CatalogPage />} />
      </Routes>
    </>,
    '/collections' + search,
    ['collections.view', 'catalog.view'],
  );
  fireEvent.click(await screen.findByText('COL-073'));
  const result = '5 个对象 · 快照 ' + snapshotId;
  await screen.findByText(result);
  fireEvent.click(screen.getByText('查看当前目录'));
  await screen.findByText('retail.goods');
  expect(screen.getByLabelText('当前查询').textContent).toBe('?source=1');
  const warning = '这里是最新目录，不是本次采集快照';
  if (snapshotId === '4') {
    // 即使列表首行还是快照 4，当前目录也已更新到快照 5。
    expect(screen.getByText(warning)).toBeVisible();
  } else {
    // 同一批次不应出现快照不符的提示。
    expect(screen.queryByText(warning)).toBeNull();
  }
  if (action === '返回原任务') {
    // 目录内再次查询后，返回入口仍要指向原任务。
    fireEvent.change(screen.getByLabelText('对象名或解释'), { target: { value: 'goods' } });
    fireEvent.click(screen.getByText('查询'));
    await screen.findByText(/objectKeyword=goods/);
  }
  fireEvent.click(screen.getByText(action));
  await screen.findByText(result);
  expect(screen.getByRole('dialog')).toHaveTextContent('COL-073');
  expect(screen.getByLabelText('采集编号')).toHaveValue('COL');
  expect(screen.getByLabelText('当前查询')).toHaveTextContent(search);
  // 原按钮随页面切换被卸载，关闭恢复的弹窗后应能从同一行继续操作。
  fireEvent.click(screen.getByRole('button', { name: '关闭' }));
  await waitFor(() => expect(screen.getByText('COL-073').closest('button')).toHaveFocus());
  expect(screen.getByLabelText('当前查询').textContent).toBe(search);
});

/**
 * 其他共用入口也只读取可选范围，失效的任务和编辑参数不能触发详情、预检或写操作。
 */
it.each([
  ['/collections?source=999&task=7', <CollectionPage />],
  ['/collections/changes?source=999&change=7', <StandaloneStructureChangePage />],
  ['/catalog?source=999&tab=changes', <CatalogPage />],
  ['/business-notes?edit=new', <BusinessNotesPage />],
  ['/business-notes?source=999&edit=new', <BusinessNotesPage />],
  ['/business-notes?source=999&detail=7', <BusinessNotesPage />],
  ['/governance?source=999', <GovernancePage />],
  ['/test-cases?testId=new', <KnowledgeTestPage />],
  ['/test-cases?source=999&testId=7&documentId=8', <KnowledgeTestPage />],
  ['/releases?source=999&prepare=1&prepareDocument=8', <KnowledgeReleasePage />],
  ['/releases?source=999&tab=active', <KnowledgeReleasePage />],
] as const)('失效来源阻断原办理并保留手选入口 %s', async (path, page) => {
  renderPage(page, path, [
    'collections.view',
    'collections.collect',
    'business-notes.submit',
    'releases.build',
    'test-cases.edit',
  ]);
  await screen.findByText('所选数据源不可用');
  expect(screen.getByRole('combobox', { name: '当前数据源' })).toBeEnabled();
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(api).toHaveBeenCalledTimes(1);
  expect(api).toHaveBeenCalledWith(expect.stringMatching(/^\/datasources\/options\?/));
});

/**
 * 每个来源页面在切页时保留输入，后退与前进到不同条件时使用对应历史。
 */
it.each([
  ['变化对象', 'keyword', <StructureChanges source="1" />],
  ['采集编号', 'taskNoKeyword', <CollectionPage />],
  ['对象名或解释', 'objectKeyword', <CatalogPage />],
] as const)('%s 跟随查询历史且切页不丢草稿', async (label, key, page) => {
  renderPage(
    <>
      <HistoryControls />
      {page}
    </>,
    '/?source=1&' + key + '=库存',
    ['collections.view', 'catalog.view'],
  );
  const input = await screen.findByLabelText(label);
  await waitFor(() => expect(input).toHaveValue('库存'));
  fireEvent.change(input, { target: { value: '商品' } });
  fireEvent.click(screen.getByText('查询'));
  await screen.findByText(new RegExp(key + '=商品'));
  fireEvent.click(screen.getByText('后退'));
  await waitFor(() => expect(input).toHaveValue('库存'));
  fireEvent.click(screen.getByText('前进'));
  await waitFor(() => expect(input).toHaveValue('商品'));
  fireEvent.change(input, { target: { value: '未提交' } });
  fireEvent.click(screen.getByText('切页'));
  await screen.findByText(/pageNum=2/);
  expect(input).toHaveValue('未提交');
});

/**
 * 表格按真实列表请求展示关键词和页码，确认回退后的原样查询不会把另一笔条件带回来。
 */
it.each([
  ['/governance', <GovernancePage />, '表名、业务名称或原注释', 'retail_product', 'retail_store'],
  ['/releases', <KnowledgeReleasePage />, '发布编号', '1001', '1002'],
] as const)('%s 前进后退同步筛选和结果，翻页保留未提交输入', async (path, page, label, a, b) => {
  vi.mocked(api).mockImplementation(async (url) => {
    // 同源下保留正式的来源选择、列表请求及分页操作。
    if (url.startsWith('/datasources/options'))
      return [{ id: '1', name: '零售', lifecycle: 'ENABLED' }];
    const [endpoint, search] = url.split('?');
    const params = new URLSearchParams(search);
    const pageNum = Number(params.get('pageNum') ?? 1);
    const result = '结果 ' + params.get('keyword') + ' 第' + pageNum + '页';
    const pagination = { pageNum, pageSize: 10, total: 11 };
    if (endpoint.endsWith('/objects')) {
      // 治理列表从目录快照中显示对象名称。
      const row = {
        observationId: '1',
        qualifiedName: result,
        pendingKinds: [],
        pendingImpacts: [],
      };
      return { page: { ...pagination, items: [row] }, currentSnapshotId: '1' };
    }
    if (endpoint.endsWith('/releases')) {
      // 发布任务以文档标题区分请求返回的记录。
      const row = { id: '1', title: result, status: 'PREPARED', createdAt: '2026-12-14T00:00:00Z' };
      return { ...pagination, items: [row] };
    }
    // 资料待定位和文档选项不影响本次筛选。
    return { ...pagination, items: [], total: 0 };
  });
  renderPage(
    <>
      <HistoryControls />
      {page}
    </>,
    path + '?source=1&keyword=' + a,
    ['governance.view', 'releases.view'],
  );
  const address = screen.getByLabelText('当前查询');
  const input = await screen.findByLabelText(label);
  await screen.findByText('结果 ' + a + ' 第1页');
  fireEvent.change(input, { target: { value: b } });
  fireEvent.click(screen.getByText('查询'));
  await screen.findByText('结果 ' + b + ' 第1页');

  // 同一页面实例内往返两笔历史，最终停在第一笔。
  for (const [direction, keyword] of [
    ['后退', a],
    ['前进', b],
    ['后退', a],
  ]) {
    fireEvent.click(screen.getByText(direction));
    await screen.findByText('结果 ' + keyword + ' 第1页');
    expect(address).toHaveTextContent('keyword=' + keyword);
    expect(input).toHaveValue(keyword);
  }
  fireEvent.click(screen.getByText('查询'));
  await waitFor(() =>
    expect(address).toHaveTextContent(path === '/governance' ? 'pageSize=10' : 'pageNum=1'),
  );
  expect(address).toHaveTextContent('keyword=' + a);
  await screen.findByText('结果 ' + a + ' 第1页');

  // 使用列表自身的下一页，结果仍按已应用条件读取，草稿不应被提交或清空。
  fireEvent.change(input, { target: { value: '未提交' } });
  fireEvent.click(screen.getByLabelText('下一页'));
  await screen.findByText('结果 ' + a + ' 第2页');
  expect(address).toHaveTextContent('pageNum=2');
  expect(input).toHaveValue('未提交');
});

/**
 * 重置后回退到只含枚举条件的地址，原样查询仍要带上折叠的筛选项。
 */
it.each([
  [
    '/governance',
    <GovernancePage />,
    'progress=IN_PROGRESS&pendingKind=COLUMN&hasPendingImpact=false',
    '治理中',
  ],
  ['/releases', <KnowledgeReleasePage />, 'status=BUILDING', '构建中'],
] as const)('%s 回退恢复枚举条件，原样查询不丢失', async (path, page, filters, selected) => {
  renderPage(
    <>
      <HistoryControls />
      {page}
    </>,
    path + '?source=1&' + filters,
    ['governance.view', 'releases.view'],
  );
  await screen.findByText(selected);
  fireEvent.click(screen.getByText('重置'));
  await waitFor(() => expect(screen.queryByText(selected)).toBeNull());
  fireEvent.click(screen.getByText('后退'));
  await screen.findByText(selected);
  fireEvent.click(screen.getByText('前进'));
  await waitFor(() => expect(screen.queryByText(selected)).toBeNull());
  fireEvent.click(screen.getByText('后退'));
  await screen.findByText(selected);
  fireEvent.click(screen.getByText('查询'));
  const address = screen.getByLabelText('当前查询');
  await waitFor(() =>
    expect(address).toHaveTextContent(path === '/governance' ? 'pageSize=10' : 'pageNum=1'),
  );
  // 参数顺序可随表单注册顺序变化，按各自的值核实。
  for (const condition of filters.split('&')) {
    expect(address).toHaveTextContent(condition);
  }
});

/**
 * 范围清除与重置含义不同，历史还原后重新提交必须带上枚举与折叠日期。
 */
it.each(['taskId', 'objectId'])('查看全部会清除 %s，重置保留入口', async (scope) => {
  const query =
    'source=1&' +
    scope +
    '=7&keyword=库存&changeType=OBJECT_ADDED&stage=COMPLETED&fromDate=2026-11-01&toDate=2026-11-03';
  renderPage(
    <>
      <HistoryControls />
      <StructureChanges source="1" />
    </>,
    '/?' + query,
    ['collections.view'],
  );
  const input = screen.getByLabelText('变化对象');
  fireEvent.click(screen.getByText('查看全部变化'));
  await waitFor(() => expect(input).toHaveValue(''));
  fireEvent.click(screen.getByText('查询'));
  await screen.findByText(/pageNum=1/);
  expect(screen.getByLabelText('当前查询').textContent).not.toMatch(
    /keyword|changeType|stage|Date|taskId|objectId/,
  );
  fireEvent.click(screen.getByText('后退'));
  fireEvent.click(screen.getByText('后退'));
  await waitFor(() => expect(input).toHaveValue('库存'));
  expect(screen.getByText('新增对象')).toBeVisible();
  expect(screen.getByText('已完成')).toBeVisible();
  fireEvent.click(screen.getByText('查询'));
  await waitFor(() =>
    expect(
      vi
        .mocked(api)
        .mock.calls.some(([path]) => decodeURIComponent(path).includes(query + '&pageNum=1')),
    ).toBe(true),
  );
  fireEvent.click(screen.getByText('重置'));
  expect(screen.getByLabelText('当前查询').textContent).toContain(scope + '=7');
  expect(input).toHaveValue('');
});
