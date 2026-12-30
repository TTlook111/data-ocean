import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { SessionContext } from '../../../src/shared/session';
import { KnowledgeDocumentPage } from '../../../src/modules/knowledge/KnowledgeDocumentPage';
import { KnowledgeTestPage } from '../../../src/modules/knowledge/KnowledgeTestPage';

/**
 * 页面使用真实题目表单和离开保护，只替换业务接口。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 当前题关联的文档在选项第二页，题单和详情带有各自的确认文档快照。
 */
function openTests(scenario: string, search = '?source=1') {
  const fromHistory = scenario === '历史修订';
  const doc = { id: '101', title: '旧仓盘点', revisionId: '8' };
  // 新增题目时可改选同源的另一份已确认文档。
  const other = { id: '102', title: '新仓盘点', revisionId: '11' };
  let test = {
    id: '9',
    question: '有多少种库存？',
    revisionId: '1',
    state: fromHistory ? 'REVIEWED' : 'DRAFT',
    version: 2,
    documentId: doc.id,
    confirmedDocument: doc,
  };
  const oldRevision = scenario === '重绑' || scenario === '任务';
  const path = '/knowledge/sources/1/test-cases';
  let attempts = 0;
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/datasources/options'))
      return [{ id: '1', name: '库存源', lifecycle: 'ENABLED' }];
    if (url.startsWith('/knowledge/sources/1/documents/101?')) {
      // 历史正文为第 1 版，题目实际绑定已经确认的第 2 版。
      const revisionId = new URLSearchParams(url.split('?')[1]).get('revisionId') ?? '8';
      return {
        document: {
          id: doc.id,
          version: 2,
          headRevisionId: '8',
          confirmedRevisionId: '8',
          state: 'CONFIRMED',
        },
        revisionId,
        content: {
          title: doc.title,
          questions: [],
          sections: [{ title: '口径', body: revisionId === '7' ? '历史盘点口径' : '当前盘点口径' }],
        },
        history: [
          { id: '8', number: 2 },
          { id: '7', number: 1 },
        ],
        requiredDocuments: [],
        references: [],
      };
    }
    if (url.startsWith(path + '/document-options?')) {
      // 筛选器不可用时仍能从列表和详情读取题目。
      if (fromHistory) {
        // 改选第二份文档后应退出原修订的阅读上下文。
        return { items: [doc, other], total: 2, pageNum: 1, pageSize: 100 };
      }
      if (scenario === '跨页') return { items: [doc], total: 1, pageNum: 1, pageSize: 100 };
      if (scenario !== '筛选') throw new Error('选项加载失败');
      const second = url.includes('pageNum=2');
      const first = Array.from({ length: 100 }, (_, i) => ({
        ...doc,
        id: String(i + 1),
        title: '其他文档' + i,
      }));
      return { items: second ? [doc] : first, total: 101, pageNum: second ? 2 : 1, pageSize: 100 };
    }
    if (url.includes('/facts?')) return [];
    if (url === path + '/999999') {
      // 失效链接不能被替换为队列中的第一道有效题。
      if (scenario === '无权') throw new ApiError(403003, '当前用户不能查看题目');
      throw new ApiError(404001, '记录不存在或当前不可访问');
    }
    if (url === path + '/8') {
      // 同一数据源下另一份文档的题目，详情接口本身可以正常返回。
      const question = '其他文档题目';
      return {
        test: { ...test, id: '8', documentId: other.id, confirmedDocument: other, question },
        content: {
          mode: 'NUMERIC',
          coverage: 'CAPABILITY',
          question,
          documentRevisionId: other.revisionId,
        },
      };
    }
    if (url === path + '/9') {
      // 首次读取失败后可重试原题，不重新执行写操作。
      if (scenario === '重试' && attempts++ === 0) throw new Error('题目读取超时');
      // 固定初始题目依据和可编辑原文。
      return {
        test,
        content: {
          mode: scenario === '跨页' ? 'EXPLANATION' : 'NUMERIC',
          expectedExplanation: '按库存台账逐项核对',
          coverage: 'CAPABILITY',
          question: test.question,
          evidence: '人工盘点',
          documentRevisionId: oldRevision ? '7' : '8',
        },
      };
    }
    if (scenario === '队列失败' && url.startsWith(path + '?')) {
      // 已有题目独立于队列读取。
      throw new Error('队列读取失败');
    }
    if (scenario === '跨页' && url.startsWith(path + '?')) {
      // 总单第二页的题目在文档队列首页之外。即使本题移出，仍有其他匹配项占据第二页。
      const params = new URLSearchParams(url.split('?')[1]);
      const matches =
        (!params.has('state') || params.get('state') === test.state) &&
        (!params.has('keyword') || test.question.includes(params.get('keyword')!));
      if (params.has('testId')) {
        // 仅按当前文档与原关键词核实指定题目，不允许取回别的题目。
        const items =
          matches && params.get('testId') === test.id && params.get('documentId') === doc.id
            ? [test]
            : [];
        return { items, total: items.length, pageNum: 1, pageSize: 1 };
      }
      const pageNum = Number(params.get('pageNum'));
      const last = { ...test, id: '8', state: 'DRAFT', question: '库存末题' };
      const items =
        pageNum === 2
          ? matches
            ? [test, last]
            : [last]
          : Array.from({ length: 20 }, (_, index) => ({
              ...test,
              id: String(29 - index),
              state: 'DRAFT',
              question: '库存题目' + index,
            }));
      return { items, total: matches ? 22 : 21, pageNum, pageSize: 20 };
    }
    if (url.startsWith(path + '?pageNum=2&pageSize=20')) {
      // 第二页有一条记录，保持有效原页，避免分页组件按单页总数纠正到第一页。
      return { items: [test], total: 21, pageNum: 2, pageSize: 20 };
    }
    return { items: [test], total: 1, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '9' });
  if (scenario === '跨页') {
    // 保存或审核后详情与队列分别回读新版本，保留原查询缓存的旧对象。
    vi.mocked(mutation).mockImplementation(async (url) => {
      const review = url.endsWith('/reviews');
      test = {
        ...test,
        version: 3,
        state: review ? 'REVIEWED' : 'DRAFT',
        question: review ? test.question : '门店销售额是多少？',
      };
      return { targetId: test.id };
    });
  }
  const state =
    scenario === '任务' || scenario === '无权'
      ? {
          releaseTestReturn: {
            taskId: '3',
            search: '?source=1',
            document: { ...doc, title: '发布限定文档', revisionId: '7' },
          },
        }
      : null;
  const router = createMemoryRouter(
    [
      { path: '/test-cases', element: <KnowledgeTestPage /> },
      { path: '/knowledge/:id', element: <KnowledgeDocumentPage /> },
    ],
    {
      initialEntries: [
        fromHistory
          ? { pathname: '/knowledge/101', search, state: { listSearch: '?source=1&pageNum=3' } }
          : { pathname: '/test-cases', search, state },
      ],
    },
  );
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <ConfigProvider button={{ autoInsertSpace: false }} theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          {/* 仅历史修订往返场景可看正文，其余场景不能借文档选项读取正文。 */}
          <SessionContext.Provider
            value={{
              userId: '1',
              username: 'fixture',
              displayName: '测试',
              version: 1,
              mustChangePassword: false,
              securityVersion: '1',
              permissionCodes: [
                'test-cases.view',
                'test-cases.edit',
                'releases.view',
                ...(scenario === '跨页' ? ['test-cases.review'] : []),
                ...(fromHistory ? ['knowledge.view'] : []),
              ],
            }}
          >
            <RouterProvider router={router} />
          </SessionContext.Provider>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return { path, router };
}

/**
 * 历史来源只控制返回路径，题单仍覆盖整份文档，题目的真实依据保持不变。
 */
it('从历史修订查看全部相关标准题，详情能分别返回原修订与核对真实依据', async () => {
  const { path, router } = openTests('历史修订');
  await screen.findByText('当前盘点口径');
  fireEvent.click(screen.getByRole('tab', { name: '修订与发布' }));
  fireEvent.click(await screen.findByText('查看修订'));
  await screen.findByText('历史盘点口径');
  fireEvent.click(screen.getByRole('link', { name: /相关标准题/ }));
  await screen.findByText('全部相关标准题');
  // 只搜索题干时仍可回到历史正文，筛选后的范围不再标为全部。
  fireEvent.change(screen.getByRole('textbox', { name: '题目关键词' }), {
    target: { value: '库存' },
  });
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await waitFor(() => expect(screen.queryByText('全部相关标准题')).toBeNull());
  const original = '/knowledge/101?source=1&revisionId=7';
  expect(screen.getByRole('link', { name: /返回历史修订.*第 1 版/ })).toHaveAttribute(
    'href',
    original,
  );
  fireEvent.click(await screen.findByRole('button', { name: '有多少种库存？' }));
  await screen.findByRole('heading', { name: '有多少种库存？' });
  expect(screen.getByRole('link', { name: '查看本题依据' })).toHaveAttribute(
    'href',
    '/knowledge/101?source=1&revisionId=8',
  );
  expect(
    vi
      .mocked(api)
      .mock.calls.filter(([url]) => url.startsWith(path + '?'))
      .every(([url]) => url.includes('documentId=101') && !url.includes('revisionId')),
  ).toBe(true);
  await waitFor(() =>
    expect(vi.mocked(api)).toHaveBeenCalledWith(path + '/document-options/101/facts?revisionId=8'),
  );
  fireEvent.click(screen.getByRole('link', { name: /返回历史修订.*第 1 版/ }));
  expect(await screen.findByText('历史盘点口径')).toBeVisible();
  expect(screen.getByText('历史修订 · 第 1 版')).toBeVisible();
  expect(router.state.location.state).toMatchObject({ listSearch: '?source=1&pageNum=3' });
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 主动改选文档后，即使再选择原文档，也不能把普通筛选当作历史入口。
 */
it('切换题单文档时清除历史修订入口', async () => {
  const { router } = openTests('历史修订', '?source=1&revisionId=7');
  fireEvent.click(await screen.findByRole('link', { name: /相关标准题/ }));
  await screen.findByRole('link', { name: /返回历史修订/ });
  for (const [title, id] of [
    ['新仓盘点', '102'],
    ['旧仓盘点', '101'],
  ]) {
    // 借助实际的文档选择器检查切出和切回后的路由与可见操作。
    const filter = screen.getByRole('combobox', { name: '关联文档' });
    await waitFor(() => expect(filter).toBeEnabled());
    fireEvent.mouseDown(filter);
    fireEvent.change(filter, { target: { value: title } });
    fireEvent.click(
      await screen.findByText(title, { selector: '.ant-select-item-option-content' }),
    );
    await waitFor(() => expect(router.state.location.search).toContain('documentId=' + id));
    expect(screen.queryByRole('link', { name: /返回历史修订/ })).toBeNull();
    expect(screen.queryByText('全部相关标准题')).toBeNull();
  }
});

/**
 * 新增期间改选文档后不得提示原文档的版号，保存后也不能拿原筛选拦截新题。
 */
it('历史修订题单新增时改选文档，按实际保存的文档打开新题', async () => {
  const { path, router } = openTests('历史修订', '?source=1&revisionId=7');
  vi.mocked(mutation).mockResolvedValue({ targetId: '8' });
  fireEvent.click(await screen.findByRole('link', { name: /相关标准题/ }));
  const create = await screen.findByRole('button', { name: '新增标准题' });
  await waitFor(() => expect(create).toBeEnabled());
  fireEvent.click(create);
  const editor = within(await screen.findByLabelText('标准题详情'));
  expect(editor.getByRole('link', { name: /返回历史修订/ })).toBeVisible();
  fireEvent.mouseDown(editor.getByRole('combobox', { name: '关联文档' }));
  fireEvent.click(
    await screen.findByText('新仓盘点', { selector: '.ant-select-item-option-content' }),
  );
  await waitFor(() =>
    expect(api).toHaveBeenCalledWith(path + '/document-options/102/facts?revisionId=11'),
  );
  expect(editor.queryByRole('link', { name: /返回历史修订/ })).toBeNull();
  fireEvent.change(editor.getByLabelText('题目'), { target: { value: '其他文档题目' } });
  fireEvent.click(editor.getByText('保存草稿'));
  await screen.findByRole('heading', { name: '其他文档题目' });
  expect(mutation).toHaveBeenCalledWith(
    path,
    'POST',
    expect.objectContaining({ documentId: '102', documentRevisionId: '11' }),
    'test-cases.edit',
    expect.any(String),
  );
  expect(router.state.location.search).toContain('documentId=102');
  expect(router.state.location.state?.documentTestReturn).toBeUndefined();
  expect(screen.queryByText('该标准题不属于当前文档')).toBeNull();
});

/**
 * 未指定文档的失效链接无法确定题目队列，只显示一次错误并返回同源原页。
 */
it('无效题目只提示一次，返回题单保留分页并去除队列定位', async () => {
  const { path, router } = openTests(
    '筛选',
    '?source=1&pageNum=2&pageSize=20&testId=999999&queuePageNum=3',
  );
  const message = await screen.findAllByText(/不存在或当前不可访问/);
  expect(message).toHaveLength(1);
  expect(screen.queryByLabelText('题目队列')).toBeNull();
  expect(screen.queryByLabelText('标准题详情')).toBeNull();
  expect(api).not.toHaveBeenCalledWith(expect.stringContaining(path + '?'));
  fireEvent.click(screen.getByRole('button', { name: '返回题单' }));
  await screen.findByText('有多少种库存？');
  expect(router.state.location.search).toBe('?source=1&pageNum=2&pageSize=20');
  expect(api).toHaveBeenCalledWith(path + '?pageNum=2&pageSize=20');
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 非数字或重复题号不能触发详情读取，也不能误读其他合法接口。
 */
it.each(['document-options', '9&testId=999999'])('题号异常时等用户返回题单 %s', async (id) => {
  openTests('筛选', '?source=1&testId=' + id);
  expect(await screen.findByText('标准题不存在或当前不可访问')).toBeVisible();
  expect(api).toHaveBeenCalledTimes(1);
  expect(api).toHaveBeenCalledWith('/datasources/options?purpose=TEST_CASES');
});

/**
 * 题号与文档都有效但归属不一致时，不能把另一文档的内容装入编辑器。
 */
it.each(['筛选', '任务'])('%s限定文档后阻断其他文档的题目', async (scenario) => {
  const { router } = openTests(scenario, '?source=1&documentId=101&testId=8');
  expect(await screen.findByText('该标准题不属于当前文档')).toBeVisible();
  expect(screen.queryByLabelText('标准题详情')).toBeNull();
  expect(screen.queryByText('其他文档题目')).toBeNull();
  expect(vi.mocked(api).mock.calls.some(([url]) => url.includes('/facts?'))).toBe(false);
  const queue = within(await screen.findByLabelText('题目队列'));
  fireEvent.click(await queue.findByText('有多少种库存？'));
  expect(await screen.findByLabelText('标准题详情')).toBeVisible();
  expect(router.state.location.search).toContain('documentId=101');
  expect(router.state.location.search).toContain('testId=9');
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 任务绑定的文档独立可读时仍允许选择同范围内的其他题，返回保留发布任务。
 */
it('题目失效时关联队列仍可切题并保留任务来源', async () => {
  const { router } = openTests('任务', '?source=1&documentId=101&testId=999999');
  const queue = within(await screen.findByLabelText('题目队列'));
  expect(await screen.findByText(/不存在或当前不可访问/)).toBeVisible();
  expect(queue.queryByRole('alert')).toBeNull();
  fireEvent.click(await queue.findByText('有多少种库存？'));
  const editor = within(await screen.findByLabelText('标准题详情'));
  expect(
    editor.getByText('发布限定文档', { selector: '.knowledge-test-context span' }),
  ).toBeVisible();
  expect(router.state.location.search).toContain('testId=9');
  expect(screen.queryByText(/不存在或当前不可访问/)).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 无权时不展示题干，允许退回原文档范围，不丢失后续返回发布任务的入口。
 */
it('无权访问时只显示一处权限反馈并能退回限定题单', async () => {
  const { router } = openTests('无权', '?source=1&documentId=101&testId=999999&queuePageNum=2');
  expect(await screen.findAllByText(/当前无权查看/)).toHaveLength(1);
  expect(screen.queryByLabelText('标准题详情')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '返回题单' }));
  await screen.findByLabelText('标准题列表');
  expect(router.state.location.search).toBe('?source=1&documentId=101');
  expect(screen.getByText('返回发布任务')).toBeVisible();
});

/**
 * 详情暂时失败只重试原编号，成功后恢复正常审核工作区。
 */
it('题目读取失败仅提供一个重试入口', async () => {
  const { path } = openTests('重试', '?source=1&testId=9');
  expect(await screen.findAllByText('题目读取超时')).toHaveLength(1);
  fireEvent.click(screen.getByRole('button', { name: '重新加载' }));
  await screen.findByLabelText('标准题详情');
  expect(await screen.findByLabelText('题目队列')).toBeVisible();
  expect(vi.mocked(api).mock.calls.filter(([url]) => url === path + '/9')).toHaveLength(2);
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 关联队列自身加载失败时只在左侧提示，右侧保留可读的题目。
 */
it('队列失败不遮挡已读取的题目', async () => {
  openTests('队列失败', '?source=1&testId=9');
  const queue = within(await screen.findByLabelText('题目队列'));
  expect(await queue.findByText('队列读取失败')).toBeVisible();
  const editor = within(await screen.findByLabelText('标准题详情'));
  expect(editor.getByRole('heading', { name: '有多少种库存？' })).toBeVisible();
  expect(screen.getAllByRole('alert')).toHaveLength(1);
});

/**
 * 新建所需的文档选项失败时，表单区统一处理，页面底部不再重复提示。
 */
it('新建的选项加载失败只提示一次', async () => {
  openTests('编辑', '?source=1&testId=new');
  expect(await screen.findAllByText('选项加载失败')).toHaveLength(1);
  expect(screen.getByRole('button', { name: '重新加载' })).toBeVisible();
  expect(screen.getByRole('button', { name: '返回题单' })).toBeVisible();
});

/**
 * 输入完整标题后能选中后续页的文档并查询该文档。
 */
it('可按第 101 份文档的标题筛选标准题', async () => {
  const { path } = openTests('筛选');
  const search = await screen.findByRole('combobox', { name: '关联文档' });
  await waitFor(() => expect(search).toBeEnabled());
  fireEvent.mouseDown(search);
  fireEvent.change(search, { target: { value: '旧仓盘点' } });
  fireEvent.click(
    await screen.findByText('旧仓盘点', { selector: '.ant-select-item-option-content' }),
  );
  await waitFor(() =>
    expect(
      vi
        .mocked(api)
        .mock.calls.some(([url]) => url.startsWith(path + '?') && url.includes('documentId=101')),
    ).toBe(true),
  );
});

/**
 * 关键词、文档与状态取交集，改条件从首页开始，进入详情后的同文档队列沿用筛选。
 */
it('标准题组合筛选保留题单和详情队列的查询范围', async () => {
  const { path, router } = openTests('筛选', '?source=1&documentId=101&pageNum=2&pageSize=20');
  const input = await screen.findByRole('textbox', { name: '题目关键词' });
  fireEvent.change(input, { target: { value: '  库存  %_  ' } });
  expect(router.state.location.search).toContain('pageNum=2');
  fireEvent.submit(input.closest('form')!);
  await waitFor(() =>
    expect(new URLSearchParams(router.state.location.search).get('keyword')).toBe('库存  %_'),
  );
  expect(router.state.location.search).not.toContain('pageNum=2');
  fireEvent.mouseDown(screen.getByRole('combobox', { name: '题目状态' }));
  fireEvent.click(await screen.findByText('草稿', { selector: '.ant-select-item-option-content' }));
  await waitFor(() => expect(router.state.location.search).toContain('state=DRAFT'));
  const read = vi
    .mocked(api)
    .mock.calls.map(([url]) => url)
    .filter((url) => url.startsWith(path + '?'))
    .at(-1)!;
  expect(Object.fromEntries(new URLSearchParams(read.split('?')[1]))).toEqual({
    keyword: '库存  %_',
    documentId: '101',
    state: 'DRAFT',
    pageNum: '1',
    pageSize: '20',
  });
  fireEvent.click(await screen.findByRole('button', { name: '有多少种库存？' }));
  await screen.findByRole('heading', { name: '有多少种库存？' });
  expect(new URLSearchParams(router.state.location.search).get('keyword')).toBe('库存  %_');
  expect(router.state.location.search).toContain('state=DRAFT');
});

/**
 * 从未指定文档的第二页打开题目时，队列既要保留匹配的当前题，也要移除办理后不再匹配的题。
 */
it.each(['审核', '改题干'])('筛选后跨页定位当前题，%s 后退出原筛选队列', async (action) => {
  const reviewing = action === '审核';
  const { router } = openTests(
    '跨页',
    '?source=1&pageNum=2&pageSize=20&state=DRAFT' + (reviewing ? '' : '&keyword=库存'),
  );
  fireEvent.click(await screen.findByRole('button', { name: '有多少种库存？' }));
  const queue = await screen.findByRole('navigation', { name: '切换标准题' });
  await within(queue).findByText('库存题目0');
  await waitFor(() =>
    expect(queue.querySelector('[aria-current]')).toHaveTextContent('有多少种库存？'),
  );
  expect(router.state.location.search).toContain('pageNum=2');
  const editor = within(screen.getByLabelText('标准题详情'));
  if (reviewing) {
    // 审核成功后已不属于草稿。
    fireEvent.click(editor.getByText('审核当前题目'));
    await screen.findByText('题目已审核');
  } else {
    // 仅改题干，状态仍为草稿，但不再包含原关键词。
    fireEvent.click(editor.getByRole('tab', { name: '问题与范围' }));
    fireEvent.change(editor.getByLabelText('题目'), { target: { value: '门店销售额是多少？' } });
    fireEvent.click(editor.getByText('保存草稿'));
    await screen.findByText('题目草稿已保存');
  }
  await waitFor(() => expect(queue.querySelector('[aria-current]')).toBeNull());
  expect(within(queue).getAllByRole('button')).toHaveLength(20);
  // 仅筛状态不需要额外请求，关键词核对只在打开和保存新版本时各发起一次。
  expect(vi.mocked(api).mock.calls.filter(([url]) => url.includes('testId=9'))).toHaveLength(
    reviewing ? 0 : 2,
  );
  expect(
    screen.getByRole('heading', { name: reviewing ? '有多少种库存？' : '门店销售额是多少？' }),
  ).toBeVisible();
});

/**
 * 任务限定文档不可清除，重置只去掉用户添加的题目条件。
 */
it('标准题重置筛选保留发布任务及限定文档', async () => {
  const { router } = openTests(
    '任务',
    '?source=1&documentId=101&keyword=库存&state=REVIEW&pageNum=2&pageSize=20',
  );
  const input = await screen.findByRole('textbox', { name: '题目关键词' });
  expect(input).toHaveValue('库存');
  expect(screen.getByText('待复核')).toBeVisible();
  fireEvent.change(input, { target: { value: '未提交的文字' } });
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  await waitFor(() =>
    expect(router.state.location.search).toBe('?source=1&documentId=101&pageSize=20'),
  );
  expect(input).toHaveValue('');
  expect(screen.getByRole('combobox', { name: '关联文档' })).toBeDisabled();
  expect(screen.getByText('返回发布任务')).toBeVisible();
  expect(router.state.location.state.releaseTestReturn.taskId).toBe('3');
});

/**
 * 选项读取失败不阻塞独立详情，新修订须主动重绑，任务入口的指定修订优先。
 */
it.each(['编辑', '重绑', '任务'])('独立读取关联文档与依据，%s', async (scenario) => {
  const { path } = openTests(scenario);
  const title = scenario === '任务' ? '发布限定文档' : '旧仓盘点';
  const list = await screen.findByLabelText('标准题列表');
  expect(await within(list).findByText(title)).toBeInTheDocument();
  fireEvent.click(within(list).getByText('有多少种库存？'));
  const editor = within(await screen.findByLabelText('标准题详情'));
  expect(editor.getByText(title, { selector: '.knowledge-test-context span' })).toBeVisible();
  if (scenario === '重绑') {
    // 重绑之前不请求失效修订的治理依据。
    expect(vi.mocked(api).mock.calls.some(([url]) => url.includes('/facts?'))).toBe(false);
    fireEvent.click(editor.getByText('重新绑定依据'));
  }
  const revisionId = scenario === '任务' ? '7' : '8';
  await waitFor(() =>
    expect(api).toHaveBeenCalledWith(path + '/document-options/101/facts?revisionId=' + revisionId),
  );
  fireEvent.change(editor.getByLabelText('数据与判定依据'), { target: { value: '复核盘点结果' } });
  fireEvent.click(editor.getByText('保存草稿'));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      path + '/9/draft',
      'PUT',
      expect.objectContaining({
        documentId: '101',
        documentRevisionId: revisionId,
        evidence: '复核盘点结果',
      }),
      'test-cases.edit',
      expect.any(String),
    ),
  );
});

/**
 * 去重数为负时，即使切回范围页保存也应定位到预期页，零仍是有效计数。
 */
it('期望去重数拒绝负数，提交时打开对应页签', async () => {
  openTests('编辑');
  const list = await screen.findByLabelText('标准题列表');
  fireEvent.click(await within(list).findByText('有多少种库存？'));
  const editor = within(await screen.findByLabelText('标准题详情'));
  const count = await editor.findByRole('spinbutton', { name: /期望去重数/ });
  fireEvent.change(count, { target: { value: '-1' } });
  fireEvent.blur(count);
  expect(count).toHaveDisplayValue('-1');
  fireEvent.click(editor.getByRole('tab', { name: '问题与范围' }));
  fireEvent.click(editor.getByText('保存草稿'));
  await waitFor(() =>
    expect(editor.getByRole('tab', { name: '预期与判定' })).toHaveAttribute(
      'aria-selected',
      'true',
    ),
  );
  expect(await editor.findByText('请输入 ≥ 0 的整数')).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.change(count, { target: { value: '0' } });
  await waitFor(() => expect(count).not.toHaveAttribute('aria-invalid', 'true'));
});
