import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { Routes, Route } from 'react-router';
import { KnowledgeDocumentPage } from '../../../src/modules/knowledge/KnowledgeDocumentPage';
import { KnowledgePage } from '../../../src/modules/knowledge/KnowledgePage';
// 只隔离网络边界，保留实际的表单、核对弹窗和失败恢复。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));

const base = '/knowledge/sources/7/documents';
const rights = [
  'knowledge.view',
  'knowledge.edit',
  'knowledge.confirm',
  'governance.view',
  'releases.view',
];
const field = { objectId: '2', kind: 'COLUMN', targetId: '11' };
const metric = { ...field, kind: 'METRIC', targetId: '19' };
const row = {
  revisionId: '14',
  document: {
    id: '6',
    version: 3,
    state: 'DRAFT',
    headRevisionId: '14',
    confirmedRevisionId: '10',
  },
  content: {
    title: '检验时效',
    purpose: '检验核对',
    questions: ['本月有多少次检验'],
    sections: [
      { title: '统计范围', body: '检验计划' },
      { title: '计算方式', body: '按检验记录计数', editorNote: '内部说明' },
    ],
  },
  history: [
    { id: '14', number: 2 },
    { id: '10', number: 1 },
  ],
  requiredDocuments: [{ id: '8', title: '检验规范' }],
  references: [
    { sectionIndex: 0, selected: true, label: '计划编号', target: field, factRevisionId: '21' },
    { sectionIndex: 1, selected: true, label: '检验次数', target: metric, factRevisionId: '22' },
  ],
};
const page = (items: unknown[]) => ({ items, pageNum: 1, pageSize: 30, total: items.length });

/** 同一来源分别读取历史和当前修订，写入回执只能使目标文档失效重读。 */
function open(detail = row, path = '/knowledge/6?source=7') {
  const read = vi.fn().mockResolvedValue(detail);
  const options = vi.fn().mockResolvedValue(
    page([
      { id: '6', title: '检验时效' },
      { id: '8', title: '检验规范' },
    ]),
  );
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/datasources/options?'))
      return [{ id: '7', name: '检测库', lifecycle: 'ENABLED' }];
    if (url === base + '/6?revisionId=10')
      return { ...row, revisionId: '10', content: { ...row.content, title: '原时效' } };
    if (url.startsWith(base + '/6?')) return read();
    if (url.startsWith(base + '?')) return options();
    if (url.endsWith('section-preview')) throw new ApiError(503001, '暂时无法核对');
    return page([{ fact: { target: field, label: '计划编号', revisionId: '21' } }]);
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '6' });
  return {
    ...renderRoutedPage(
      <Routes>
        <Route path="/knowledge/:id" element={<KnowledgeDocumentPage />} />
        <Route path="*" element={<span>已返回</span>} />
      </Routes>,
      path,
      rights,
    ),
    read,
    options,
  };
}
const fill = (name: string, value: string) =>
  fireEvent.change(screen.getByLabelText(name), { target: { value } });

/**
 * 目录的序号不得改写业务标题，切换应同步选中态、实际正文与编辑顺序。
 */
it('阅读和编辑按同一顺序列出章节，保留完整长标题和当前项', async () => {
  const title = '设备编号、站点归属、检验批次、计划完成日期与实际完成日期';
  open({
    ...row,
    content: {
      ...row.content,
      sections: [row.content.sections[0], { ...row.content.sections[1], title }],
    },
  });
  const directory = within(await screen.findByRole('navigation', { name: '文档章节' }));
  const first = directory.getByRole('button', { name: '统计范围' });
  const second = directory.getByRole('button', { name: title });
  expect(first).toHaveAttribute('aria-current', 'true');
  expect(first).toHaveTextContent('01');
  expect(second).toHaveTextContent('02');
  fireEvent.click(second);
  expect(first).not.toHaveAttribute('aria-current');
  expect(second).toHaveAttribute('aria-current', 'true');
  expect(directory.getByText('2 / 2')).toBeVisible();
  expect(screen.getByRole('heading', { name: title })).toBeVisible();
  await press('编辑草稿');
  const editor = within(await screen.findByRole('navigation', { name: '文档编辑分区' }));
  const editChapter = editor.getByRole('button', { name: title });
  expect(editChapter).toHaveTextContent('02');
  fireEvent.click(editChapter);
  expect(editChapter).toHaveAttribute('aria-current', 'page');
  expect(screen.getByRole('textbox', { name: '章节名称' })).toHaveValue(title);
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 第一页不含目标时仍可按名称找到它，下一次搜索不能丢掉刚选中的确切修订。
 */
it('搜索未加载的治理依据并保留跨关键词选择', async () => {
  open();
  const original = vi.mocked(api).getMockImplementation()!;
  const remote = { objectId: '7', kind: 'RELATION', targetId: '812' };
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url.startsWith('/knowledge/sources/7/facts?')) {
      // 远端关键词只返回当前来源的可用目标，默认列表不提供该关联。
      const term = new URLSearchParams(url.split('?')[1]).get('keyword');
      if (term === '设备归属') {
        return page([{ fact: { target: remote, label: '设备归属', revisionId: '35' } }]);
      }
      return {
        ...page([{ fact: { target: field, label: '计划编号', revisionId: '21' } }]),
        total: 43,
      };
    }
    return original(url, options);
  });
  await press('编辑草稿');
  await press('统计范围');
  const selector = screen.getByRole('combobox', { name: '已确认治理依据' });
  fireEvent.mouseDown(selector);
  fireEvent.change(selector, { target: { value: '设备归属' } });
  fireEvent.click(
    await screen.findByText('设备归属 · 关联', { selector: '.ant-select-item-option-content' }),
  );
  fireEvent.change(selector, { target: { value: '计划编号' } });
  await screen.findByText('计划编号 · 字段', { selector: '.ant-select-item-option-content' });
  fireEvent.keyDown(selector, { key: 'Escape', code: 'Escape' });
  await press('计算方式');
  await press('统计范围');
  expect(screen.getByText('设备归属 · 关联')).toBeVisible();
  await press('保存草稿');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    sections: [
      {
        facts: [
          { ...field, revisionId: '21' },
          { ...remote, revisionId: '35' },
        ],
      },
      { facts: [{ ...metric, revisionId: '22' }] },
    ],
  });
});

it('分章查看依据后展开全篇，并按指标而不是字段定位回治理工作台', async () => {
  const { router } = open();
  await press('计算方式');
  await press('查看本节关联的治理依据（1 项）');
  await screen.findByText('检验规范');
  expect(screen.queryByText('计划编号')).toBeNull();
  await press('查看全部依据');
  await screen.findByText('计划编号');
  await press('查看治理：检验次数');
  await waitFor(() => expect(router.state.location.pathname).toBe('/governance/2'));
  expect(new URLSearchParams(router.state.location.search).get('candidate')).toBe('19');
  expect(router.state.location.search).toContain('section=metrics');
});
it('历史修订不可编辑，返回后只确认当前真实修订，回读成功才提供发布入口', async () => {
  const { router, read } = open();
  fireEvent.click(await screen.findByRole('tab', { name: '修订与发布' }));
  await press('查看修订');
  await screen.findByText('原时效');
  expect(screen.queryByText('编辑草稿')).toBeNull();
  expect(screen.queryByText('确认文档')).toBeNull();
  await press('返回当前修订');
  await press('确认文档');
  await press('继续核对');
  expect(mutation).not.toHaveBeenCalled();
  await press('确认文档');
  read.mockResolvedValue({ ...row, document: { ...row.document, state: 'CONFIRMED' } });
  await press('确认当前修订');
  await press('核对发布准备');
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    base + '/6/confirmations',
    'POST',
    { revisionId: '14', expectedVersion: 3 },
    'knowledge.confirm',
  ]);
  await waitFor(() => expect(router.state.location.pathname).toBe('/releases'));
  expect(router.state.location.search).toContain('documentId=6');
});
it('用途、问题、章节和逐节依据不完整时禁止确认并标出所有缺失', async () => {
  open({
    ...row,
    content: {
      ...row.content,
      purpose: ' ',
      questions: [],
      sections: [{ title: '缺少', body: ' ' }],
    },
    references: [],
  });
  const confirm = await screen.findByRole('button', { name: '确认文档' });
  expect(confirm).toBeDisabled();
  expect(confirm).toHaveAccessibleDescription(
    '确认前需补齐用途、代表性问题、章节正文、逐节治理依据',
  );
  expect(mutation).not.toHaveBeenCalled();
});

it('编辑时只移除确认删除的新章节，保留其余引用，原样重试用同一命令', async () => {
  const { options } = open();
  options.mockRejectedValueOnce(new ApiError(503001, '依赖列表中断'));
  vi.mocked(mutation).mockRejectedValueOnce(new Error('响应中断'));
  await press('编辑草稿');
  await press('引用文档');
  await press('重试');
  await waitFor(() => expect(options).toHaveBeenCalledTimes(2));
  await press('文档职责');
  fill('代表性问题', ' 检验次数 \n \n 复检次数 ');
  await press('添加章节');
  const section = within(await screen.findByLabelText('第 3 节'));
  fireEvent.change(section.getByLabelText('章节名称'), { target: { value: '临时章节' } });
  await press('移除第 3 节');
  await press('保留');
  expect(section.getByLabelText('章节名称')).toHaveValue('临时章节');
  await press('移除第 3 节');
  await press('移除');
  await waitFor(() => expect(screen.queryByLabelText('第 3 节')).toBeNull());
  await press('保存草稿');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  await waitFor(() => expect(screen.getByRole('button', { name: '保存草稿' })).toBeEnabled());
  await press('保存草稿');
  await screen.findByText('编辑草稿');
  const [first, second] = vi.mocked(mutation).mock.calls;
  expect(first[4]).toBe(second[4]);
  expect(first[2]).toMatchObject({
    expectedVersion: 3,
    questions: ['检验次数', '复检次数'],
    requiredDocuments: ['8'],
    sections: [
      { facts: [{ ...field, revisionId: '21' }] },
      { editorNote: '内部说明', facts: [{ ...metric, revisionId: '22' }] },
    ],
  });
});
it('离开未保存文档可返回继续编辑，写入期间再次离开被拦截，失败时仍保留草稿', async () => {
  const { router } = open();
  let reject!: (error: Error) => void;
  vi.mocked(mutation).mockImplementation(
    () =>
      new Promise((_, fail) => {
        reject = fail;
      }),
  );
  await press('编辑草稿');
  fill('文档名称', '拟修订');
  const leaving = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(leaving);
  expect(leaving.defaultPrevented).toBe(true);
  await act(async () => {
    await router.navigate('/knowledge');
  });
  await press('继续编辑');
  expect(screen.getByLabelText('文档名称')).toHaveValue('拟修订');
  await press('保存草稿');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  await act(async () => {
    await router.navigate('/knowledge');
  });
  expect(router.state.location.pathname).toBe('/knowledge/6');
  await act(async () => reject(new Error('写入中断')));
  await press('取消');
  await press('继续编辑');
  expect(screen.getByLabelText('文档名称')).toHaveValue('拟修订');
  await press('取消');
  await press('放弃修改');
  await screen.findByText('编辑草稿');
});
it('新建文档按回执进入详情，取消未保存的新文档则回到原列表', async () => {
  const { router } = open(row, '/knowledge/new?source=7');
  await screen.findByLabelText('文档名称');
  fill('文档名称', '检验时效');
  await press('取消');
  await press('继续编辑');
  await press('保存草稿');
  await screen.findByRole('heading', { name: '检验时效' });
  expect(router.state.location.pathname).toBe('/knowledge/6');
  expect(vi.mocked(mutation).mock.calls[0][0]).toBe(base);
  await act(async () => {
    await router.navigate('/knowledge/new?source=7');
  });
  await screen.findByLabelText('文档名称');
  fill('文档名称', '另一文档');
  await press('取消');
  await press('放弃修改');
  await waitFor(() => expect(router.state.location.pathname).toBe('/knowledge'));
  expect(router.state.location.search).toBe('?source=7');
});

/** 列表读回失败、翻页与重新进入草稿都不能串用其他来源或其他修订。 */
it('文档检索重试后进入指定修订，再按返回位置恢复焦点与筛选', async () => {
  const result = { id: '6', title: '检验时效', version: 3, state: 'DRAFT' };
  const list = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '暂不可用'))
    .mockResolvedValue({ items: [result], pageSize: 10, total: 24 });
  vi.mocked(api).mockImplementation(async (url) =>
    url.includes('/options?') ? [{ id: '7', name: '检验', lifecycle: 'ENABLED' }] : list(url),
  );
  const { router } = renderRoutedPage(
    <Routes>
      <Route path="/knowledge" element={<KnowledgePage />} />
      <Route path="*" element={<div>已转至目标页面</div>} />
    </Routes>,
    '/knowledge?source=7',
    [...rights, 'knowledge.generate'],
  );
  await press('重新加载');
  await screen.findByText(result.title);
  fill('文档名称', ' 检验 ');
  await press('查询');
  await waitFor(() =>
    expect(new URLSearchParams(router.state.location.search).get('keyword')).toBe('检验'),
  );
  const pageTwo = await waitFor(() => {
    const page = screen.getByText('2');
    expect(page.closest('footer')).toHaveAttribute('aria-busy', 'false');
    expect(page).toBeVisible();
    return page;
  });
  fireEvent.click(pageTwo);
  await waitFor(() => expect(router.state.location.search).toContain('pageNum=2'));
  await press('编辑草稿');
  await waitFor(() => expect(router.state.location.pathname).toBe('/knowledge/6'));
  const { listSearch, editVersion } = router.state.location.state;
  expect(editVersion).toBe(3);
  expect(listSearch).toContain('pageNum=2');
  await act(async () => {
    await router.navigate('/knowledge' + listSearch, { state: { focusDocument: '6' } });
  });
  await waitFor(() => expect(screen.getByRole('button', { name: result.title })).toHaveFocus());
  await press('重置');
  await waitFor(() => expect(screen.getByLabelText('文档名称')).toHaveValue(''));
  for (const [label, url] of [
    [result.title, '/knowledge/6'],
    ['新增文档', '/knowledge/new'],
    ['生成知识文档', '/knowledge/plans/new'],
    ['查看治理依据', '/governance'],
  ]) {
    await press(label);
    await waitFor(() => expect(router.state.location.pathname).toBe(url));
    expect(router.state.location.search).toBe('?source=7');
    expect(router.state.location.state?.editVersion).toBeUndefined();
    await act(async () => {
      await router.navigate(-1);
    });
  }
});

it('读取文档重试后，未填写的新增章节在保存时定位，移除后可以继续核对', async () => {
  const { read } = open();
  read.mockRejectedValueOnce(new ApiError(503001, '读取中断'));
  await press('重新加载');
  await press('编辑草稿');
  await press('添加章节');
  await press('文档职责');
  await press('保存草稿');
  await screen.findByText('请填写章节名称');
  expect(mutation).not.toHaveBeenCalled();
  await press('移除第 3 节');
  expect(screen.queryByRole('dialog')).toBeNull();
  await press('核对治理正文');
  await screen.findByText('服务暂时不可用，请稍后重试');
  expect(vi.mocked(api).mock.calls.filter(([url]) => url.endsWith('section-preview'))).toHaveLength(
    1,
  );
});
it('没有来源的旧链接退回列表，不能猜测当前文档归属', async () => {
  const { router, read } = open(row, '/knowledge/6');
  await press('返回列表');
  await waitFor(() => expect(router.state.location.pathname).toBe('/knowledge'));
  expect(read).not.toHaveBeenCalled();
});
