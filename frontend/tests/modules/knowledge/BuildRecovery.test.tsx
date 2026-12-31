import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { Routes, Route } from 'react-router';
import { KnowledgeReleaseBuildPage } from '../../../src/modules/knowledge/KnowledgeReleaseBuildPage';
// 保留实际的任务控制、回执处理、弹窗和路由。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
const path = '/knowledge/sources/2/releases/41';
const createdAt = '2026-12-12T12:00:00Z';
const rights = [
  'releases.view',
  'releases.build',
  'releases.test',
  'releases.publish',
  'knowledge.view',
  'test-cases.view',
  'test-cases.judge',
];
const run = {
  id: 'run-5',
  candidateId: '12',
  buildId: 'build',
  state: 'PENDING_JUDGMENT',
  createdAt,
};
const question = {
  id: '7',
  testId: '8',
  testRevisionId: '9',
  revision: 2,
  question: '核对通过数',
  mode: 'EXPLANATION',
  expected: '按记录',
  basis: '编号定义',
  state: 'PENDING_JUDGMENT',
  judgment: null,
  evidence: [],
  actualCount: null,
  statement: null,
  executorId: '1',
};
const validation = {
  run,
  history: [run],
  canReadResults: true,
  canReadEvidence: true,
  questions: [question],
};
const active = {
  id: '23',
  batchId: '23',
  revision: 3,
  title: '结果统计',
  availability: 'AVAILABLE',
  switchedAt: createdAt,
  verifiedAt: createdAt,
};
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));
Object.defineProperty(HTMLElement.prototype, 'scrollTo', { configurable: true, value: vi.fn() });
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
  vi.unstubAllGlobals();
  sessionStorage.clear();
});
/** 回读的任务状态由用例单独推进，单凭写操作成功不得判定为已生效。 */
function begin(status: string) {
  const task = {
    id: '41',
    candidateId: '12',
    documentId: '13',
    documentRevisionId: '17',
    title: '结果统计',
    fingerprint: 'case-a',
    version: 5,
    createdAt,
    status,
  };
  const data = {
    sourceName: '运营库',
    task,
    history: [],
    builds: [{ id: 'build', state: status === 'BUILDING' ? 'RUNNING' : 'SUCCEEDED', createdAt }],
    issues: [],
    documentRevisionNumber: 3,
  };
  const read = vi.fn().mockResolvedValue(data);
  const publish = vi.fn().mockResolvedValue({ published: active, active, canReconcile: false });
  const preview = vi.fn().mockResolvedValue({
    reviewToken: 'accepted',
    verifiedChunks: 4,
    targetRevision: 3,
    candidateId: '12',
    title: task.title,
  });
  const checks = vi
    .fn()
    .mockResolvedValue({ history: [], questions: [], canReadResults: true, canReadEvidence: true });
  const receipts = vi.fn().mockResolvedValue({ state: 'COMMITTED', target: { id: '41' } });
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url === path) return read(options);
    if (url === path + '/publication') return publish();
    if (url === path + '/impact-preview') return preview(options?.body);
    if (url.includes('/validations?')) return checks();
    if (url.startsWith('/commands/')) return receipts(url);
    if (url.endsWith('/rollback-history')) return null;
    throw new Error('未预期的读取 ' + url);
  });
  vi.mocked(mutation).mockResolvedValue({ targetId: '41' });
  const mount = () =>
    renderRoutedPage(
      <Routes>
        <Route path="/releases/:id" element={<KnowledgeReleaseBuildPage />} />
        <Route path="*" element={<div>已切换页面</div>} />
      </Routes>,
      '/releases/41?source=2',
      rights,
    );
  return { read, publish, preview, checks, receipts, data, mount };
}
it('构建消息和断线只回读原快照，验证丢失回执后核实同一个命令', async () => {
  const { read, data, mount, receipts } = begin('BUILDING');
  let notify!: () => void;
  let drop!: () => void;
  const close = vi.fn();
  vi.stubGlobal(
    'EventSource',
    class {
      constructor() {
        drop = () => this.onerror?.();
      }
      onerror?: () => void;
      addEventListener(name: string, handler: () => void) {
        if (name === 'knowledge-build.updated') notify = handler;
      }
      close = close;
    },
  );
  const { unmount } = mount();
  await screen.findByRole('heading', { name: data.task.title });
  await waitFor(() => expect(notify).toBeDefined());
  act(notify);
  await waitFor(() => expect(read).toHaveBeenCalledTimes(2));
  expect(read.mock.calls.at(-1)![0]).toMatchObject({ headers: { 'X-DataOcean-Poll': '1' } });
  read.mockResolvedValue({
    ...data,
    task: { ...data.task, status: 'READY_FOR_VALIDATION', version: 6 },
    builds: [{ ...data.builds[0], state: 'SUCCEEDED' }],
  });
  act(drop);
  await screen.findByText('运行验证');
  expect(close).toHaveBeenCalled();
  expect(mutation).not.toHaveBeenCalled();
  vi.mocked(mutation).mockRejectedValueOnce(new Error('回执中断'));
  await press('运行验证');
  await screen.findByText('核实原提交');
  const [url, , body, , command] = vi.mocked(mutation).mock.calls[0];
  expect(url).toBe(path + '/validations');
  expect(body).toEqual({ buildId: 'build', expectedVersion: 6 });
  unmount();
  mount();
  await press('核实原提交');
  await waitFor(() =>
    expect(receipts).toHaveBeenCalledWith('/commands/' + command + '?operationCode=releases.test'),
  );
  await screen.findByText('运行验证');
  expect(mutation).toHaveBeenCalledOnce();
});
it('失败构建重试使用原指纹，恢复页面后原命令不存在才重投', async () => {
  const { mount, receipts } = begin('BUILD_FAILED');
  vi.mocked(mutation).mockRejectedValueOnce(new Error('断线'));
  receipts.mockRejectedValueOnce(new ApiError(404001, '未受理'));
  const first = mount();
  await press('重新构建候选');
  await screen.findByText('核实原提交');
  first.unmount();
  mount();
  await press('核实原提交');
  await press('重试原提交');
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(2));
  const [a, b] = vi.mocked(mutation).mock.calls;
  expect(a).toEqual(b);
  expect(a[2]).toEqual({ expectedVersion: 5, fingerprint: 'case-a' });
});
it('取消任务校验空原因，回执中断后关闭重开只核实原请求', async () => {
  const { mount, receipts } = begin('PREPARED');
  mount();
  await press('取消任务');
  await press('确认取消');
  await screen.findByText('请填写取消原因');
  expect(mutation).not.toHaveBeenCalled();
  vi.mocked(mutation).mockRejectedValueOnce(new Error('结果未知'));
  fireEvent.change(screen.getByLabelText('取消原因'), { target: { value: ' 范围重复 ' } });
  await press('确认取消');
  await screen.findByText('核实原提交');
  await press('继续办理');
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  await press('取消任务');
  expect(await screen.findByDisplayValue('范围重复')).toBeDisabled();
  await press('核实原提交');
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(receipts).toHaveBeenCalledOnce();
  expect(mutation).toHaveBeenCalledOnce();
  expect(vi.mocked(mutation).mock.calls[0][2]).toEqual({
    reason: '范围重复',
    expectedVersion: 5,
    fingerprint: 'case-a',
  });
});
it('发布依据未就绪时不提交，重新核对后回读实际生效入口', async () => {
  const { mount, preview, read, data } = begin('READY_TO_PUBLISH');
  preview.mockRejectedValueOnce(new ApiError(409302, '索引尚未就绪'));
  const { router } = mount();
  await press('确认发布');
  const dialog = within(await screen.findByRole('dialog'));
  await dialog.findByText('发布检查未通过');
  expect(dialog.getByRole('button', { name: '确认发布' })).toBeDisabled();
  fireEvent.click(dialog.getByText('重新核对'));
  await dialog.findByText(/4 个片段已核实/);
  read.mockResolvedValue({ ...data, task: { ...data.task, status: 'PUBLISHED', version: 6 } });
  fireEvent.click(dialog.getByRole('button', { name: '确认发布' }));
  await screen.findByText('本次发布结果');
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    path + '/publish',
    'POST',
    { expectedVersion: 5, reviewToken: 'accepted' },
    'releases.publish',
  ]);
  await press('查看当前生效');
  await waitFor(() => expect(router.state.location.pathname).toBe('/releases/versions/23'));
  expect(router.state.location.state.publishedVersionReturn.taskId).toBe('41');
});
/**
 * 发布写入后任务先于正式入口返回，不能把自己的新版本提示成另一人修改。
 */
it('发布成功回读期间不误报版本变化，仍等待真实入口', async () => {
  const { mount, data, read, checks } = begin('READY_TO_PUBLISH');
  mount();
  await press('确认发布');
  const dialog = within(await screen.findByRole('dialog'));
  await dialog.findByText(/4 个片段已核实/);
  let finish!: () => void;
  checks.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        // 保持原验证回读进行中，让任务的真实版本先更新。
        finish = () => resolve(validation);
      }),
  );
  read.mockResolvedValue({ ...data, task: { ...data.task, status: 'PUBLISHED', version: 6 } });
  const confirm = dialog.getByRole('button', { name: '确认发布' });
  fireEvent.click(confirm);
  await screen.findByText('本次发布结果');
  expect(dialog.queryByText(/任务已变化/)).toBeNull();
  expect(confirm).toBeDisabled();
  await act(async () => finish());
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(mutation).toHaveBeenCalledOnce();
});

it('发布核对未返回有效片段时不得确认，修订变化后原窗口仍不能确认', async () => {
  const { mount, preview, data } = begin('READY_TO_PUBLISH');
  preview.mockResolvedValueOnce({ verifiedChunks: 0, reviewToken: 'stale' });
  const { cache } = mount();
  await press('确认发布');
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(await dialog.findByRole('button', { name: '重新加载' }));
  await dialog.findByText(/4 个片段已核实/);
  await act(async () => {
    cache.setQueryData(['release-build', '2', '41'], {
      ...data,
      task: { ...data.task, version: 6 },
    });
  });
  await dialog.findByText('任务已变化，请关闭窗口后重新核对。');
  expect(dialog.getByRole('button', { name: '确认发布' })).toBeDisabled();
  expect(mutation).not.toHaveBeenCalled();
});
it('待裁定题在重新核权被拒后收起投影和判定入口', async () => {
  const { mount, checks } = begin('AWAITING_JUDGMENT');
  checks.mockResolvedValue(validation);
  const { cache } = mount();
  await press('处理 1 道待裁定题');
  await screen.findByLabelText('裁定依据');
  checks.mockRejectedValue(new ApiError(403003, '不可查看逐题证据'));
  await act(async () => {
    await cache.invalidateQueries({ queryKey: ['release-validation'] });
  });
  await screen.findByText('当前无权查看这些内容');
  expect(screen.queryByText('处理 1 道待裁定题')).toBeNull();
  expect(screen.queryByLabelText('裁定依据')).toBeNull();
  expect(screen.queryByText(question.question)).toBeNull();
});
it('核实发布结果重新读取被拒后撤下基于旧缓存的核实动作', async () => {
  const { mount, publish } = begin('PUBLISH_RECONCILE');
  publish.mockResolvedValue({ canReconcile: true, issue: '等待核实实际切换' });
  const { cache } = mount();
  await screen.findByRole('button', { name: '核实实际生效入口' });
  publish.mockRejectedValue(new ApiError(403003, '失权'));
  await act(async () => {
    await cache.invalidateQueries({ queryKey: ['release-publication'] });
  });
  await screen.findByText('当前无权查看这些内容');
  expect(screen.queryByText('核实实际生效入口')).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});

/** 结果待核实只触发核实，不会用新版本再做一次发布。 */
it('结果待核实在回执中断后恢复，原绑定为撤下状态时提供记录入口', async () => {
  const { mount, publish, data, read } = begin('PUBLISH_RECONCILE');
  publish
    .mockRejectedValueOnce(new ApiError(503001, '网络中断'))
    .mockResolvedValue({ canReconcile: true, issue: '核实中' });
  vi.mocked(mutation).mockRejectedValueOnce(new Error('结果中断'));
  const first = mount();
  await press('重新加载');
  await press('核实实际生效入口');
  await screen.findByText('核实原提交');
  first.unmount();
  const { router } = mount();
  await screen.findByText('核实原提交');
  read.mockResolvedValue({ ...data, task: { ...data.task, status: 'PUBLISHED', version: 6 } });
  publish.mockResolvedValue({
    published: active,
    active: { ...active, id: '24', availability: 'WITHDRAWN' },
  });
  await press('核实原提交');
  await press('查看撤下记录');
  await waitFor(() => expect(router.state.location.pathname).toBe('/releases/versions/24'));
  expect(mutation).toHaveBeenCalledOnce();
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 3)).toEqual([
    path + '/reconciliations',
    'POST',
    { expectedVersion: 5 },
  ]);
});
it('异常题只能查看既有结果，待裁定题按实际运行修订提交人工结论', async () => {
  const { mount, checks } = begin('VALIDATION_ERROR');
  checks.mockResolvedValue({
    ...validation,
    questions: [{ ...question, state: 'EXECUTION_ERROR', failureCode: 'UNKNOWN' }],
  });
  const first = mount();
  await press('查看异常题');
  const opened = within(await screen.findByRole('dialog'));
  expect(opened.queryByLabelText('裁定依据')).toBeNull();
  fireEvent.click(opened.getAllByRole('button', { name: '关闭' }).at(-1)!);
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(mutation).not.toHaveBeenCalled();
  first.unmount();
  const judging = begin('AWAITING_JUDGMENT');
  judging.checks.mockResolvedValue(validation);
  judging.mount();
  await press('处理 1 道待裁定题');
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(await dialog.findByRole('radio', { name: '未通过' }));
  fireEvent.change(dialog.getByLabelText('裁定依据'), { target: { value: ' 缺少依据 ' } });
  fireEvent.click(dialog.getByRole('button', { name: '确认裁定' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    path + '/validations/run-5/results/7/judgment',
    'POST',
    { expectedVersion: 5, decision: 'FAILED', reason: '缺少依据' },
    'test-cases.judge',
  ]);
});

/**
 * 分别控制任务和逐题结果的回读时机，覆盖先收到新任务版本的真实顺序。
 */
it('自己的裁定成功后等待逐题结果时不误报版本冲突', async () => {
  const { mount, data, read, checks } = begin('AWAITING_JUDGMENT');
  checks.mockResolvedValue(validation);
  mount();
  await press('处理 1 道待裁定题');
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(dialog.getByRole('radio', { name: '通过' }));
  fireEvent.change(dialog.getByLabelText('裁定依据'), { target: { value: '已核对' } });
  let finish!: () => void;
  checks.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        // 模拟慢速结果查询，先让任务版本从 5 推进到 6。
        finish = () => resolve(validation);
      }),
  );
  read.mockResolvedValue({
    ...data,
    task: { ...data.task, version: 6, status: 'READY_TO_PUBLISH' },
  });
  await press('确认裁定');
  await screen.findByRole('button', { name: '确认发布' });
  expect(dialog.queryByText(/任务已变化/)).toBeNull();
  expect(dialog.getByLabelText('裁定依据')).toBeDisabled();
  await act(async () => finish());
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(mutation).toHaveBeenCalledOnce();
});

/**
 * 别人先完成操作时仍须阻止把旧证据提交到新版本。
 */
it('裁定前任务版本变化仍阻断旧提交', async () => {
  const { mount, data, checks } = begin('AWAITING_JUDGMENT');
  checks.mockResolvedValue(validation);
  const { cache } = mount();
  await press('处理 1 道待裁定题');
  const dialog = within(await screen.findByRole('dialog'));
  await act(async () => {
    // 未发送本人的命令，版本变化属于外部更新。
    cache.setQueryData(['release-build', '2', '41'], {
      ...data,
      task: { ...data.task, version: 6 },
    });
  });
  await waitFor(() => expect(dialog.getByText(/任务已变化/)).toBeVisible());
  expect(dialog.getByRole('button', { name: '确认裁定' })).toBeDisabled();
  expect(mutation).not.toHaveBeenCalled();
});

it('补题、查看当前修订与旧候选均绑定确切文档和任务', async () => {
  const { mount, data, read } = begin('PREPARED');
  read.mockRejectedValueOnce(new ApiError(503001, '重试')).mockResolvedValue({
    ...data,
    issues: ['缺少已审核的关键题'],
    history: [
      {
        id: '22',
        documentId: '13',
        documentRevisionId: '15',
        documentRevisionNumber: 2,
        title: '原范围',
        status: 'CANCELED',
        builds: [],
      },
    ],
  });
  const { router } = mount();
  await press('重新加载');
  await press('准备相关题单');
  await waitFor(() => expect(router.state.location.pathname).toBe('/test-cases'));
  expect(router.state.location.state.releaseTestReturn).toMatchObject({
    taskId: '41',
    document: { id: '13', revisionId: '17' },
  });
  await act(async () => {
    await router.navigate(-1);
  });
  await press('查看文档');
  await waitFor(() => expect(router.state.location.search).toContain('revisionId=17'));
  await act(async () => {
    await router.navigate(-1);
  });
  fireEvent.click(await screen.findByText(/原范围 · r2/));
  await press('查看原修订');
  await waitFor(() => expect(router.state.location.search).toContain('revisionId=15'));
  expect(router.state.location.state.releaseReturn.focus).toBe('release-history-document-22');
});

/** 人工裁定必须看到实际片段的同版依据，失联恢复不能重复判定。 */
it('恢复裁定区分零值、空值和缺行，原运行的回执按原命令核实', async () => {
  const { mount, checks, receipts } = begin('AWAITING_JUDGMENT');
  const expectedMetric = {
    unit: '件',
    points: [
      { date: '2026-12-02', state: 'VALUE', value: '0' },
      { date: '2026-12-03', state: 'NULL', value: null },
    ],
  };
  const actualMetric = {
    unit: '件',
    points: [
      { date: '2026-12-02', state: 'MISSING', value: null },
      { date: '2026-12-03', state: 'NULL', value: null },
    ],
  };
  checks.mockRejectedValueOnce(new ApiError(503001, '读取失败')).mockResolvedValue({
    ...validation,
    questions: [
      {
        ...question,
        expectedMetric,
        actualMetric,
        evidence: [
          {
            ordinal: 0,
            body: '以验收事件为准',
            evidence: [
              { kind: 'COLUMN', targetId: '17', factRevisionId: '781' },
              { kind: 'METRIC', targetId: '18', factRevisionId: '912' },
            ],
          },
        ],
      },
    ],
  });
  vi.mocked(mutation).mockRejectedValueOnce(new Error('判定写入中断'));
  const first = mount();
  await press('重新加载');
  await press('处理 1 道待裁定题');
  const modal = within(await screen.findByRole('dialog'));
  expect(within(modal.getByLabelText('预期与判定依据')).getByText('0')).toBeInTheDocument();
  expect(within(modal.getByLabelText('完整实际结果')).getByText('无记录')).toBeInTheDocument();
  expect(modal.getAllByText('空值')).toHaveLength(2);
  fireEvent.click(modal.getByText('同版治理引用 · 2 项'));
  await waitFor(() => expect(modal.getByText('确认修订 912')).toBeVisible());
  expect(modal.getByText('确认修订 781')).toBeVisible();
  fireEvent.click(modal.getByRole('radio', { name: '未通过' }));
  fireEvent.change(modal.getByLabelText('裁定依据'), { target: { value: '日期缺失' } });
  await press('确认裁定');
  await screen.findByText('核实原提交');
  first.unmount();
  mount();
  await press('处理 1 道待裁定题');
  expect(await screen.findByLabelText('裁定依据')).toHaveValue('日期缺失');
  expect(screen.getByRole('radio', { name: '未通过' })).toBeChecked();
  await press('核实原提交');
  await waitFor(() => expect(receipts).toHaveBeenCalledOnce());
  expect(receipts.mock.calls[0][0]).toContain(vi.mocked(mutation).mock.calls[0][4]);
  expect(mutation).toHaveBeenCalledOnce();
});

it('合并发布重开后能核对原批次，不能因选项列表刷新而替换成员', async () => {
  const { mount } = begin('READY_TO_PUBLISH');
  const original = vi.mocked(api).getMockImplementation()!;
  const extra = { id: '42', documentId: '22', version: 7, title: '配套文档' };
  const list = vi
    .fn()
    .mockRejectedValueOnce(new Error('读取中断'))
    .mockResolvedValue({ items: [extra], pageSize: 100, pageNum: 1, total: 1 });
  const rows = [
    { taskId: '41', title: '结果统计', targetRevision: 3 },
    { taskId: '42', title: '配套文档', targetRevision: 2 },
  ];
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url.includes('READY_TO_PUBLISH')) return list();
    if (url.endsWith('/publication-batches/impact-preview')) return { rows, reviewToken: 'batch' };
    if (url.endsWith('/publication-batches/41'))
      return { rows, status: 'PUBLISHED', id: '41', rollback: null };
    return original(url, options);
  });
  vi.mocked(mutation).mockRejectedValueOnce(new Error('连接中断'));
  const first = mount();
  await press('合并发布');
  await press('重新加载');
  fireEvent.mouseDown(screen.getByRole('combobox', { name: '同批发布文档' }));
  fireEvent.click(
    await screen.findByText('配套文档 · 42', { selector: '.ant-select-item-option-content' }),
  );
  await press('核对发布范围');
  await press('确认整批发布');
  await screen.findByText('核实原提交');
  first.unmount();
  list.mockResolvedValue({
    items: [{ ...extra, version: 8 }],
    pageNum: 1,
    pageSize: 100,
    total: 1,
  });
  mount();
  await press('合并发布');
  const dialog = within(await screen.findByRole('dialog'));
  await dialog.findByText('核实原提交');
  expect(await dialog.findByText('配套文档 · 42')).toBeInTheDocument();
  await press('核实原提交');
  await dialog.findByText('已发布');
  expect(mutation).toHaveBeenCalledOnce();
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    members: [
      { taskId: '41', expectedVersion: 5 },
      { taskId: '42', expectedVersion: 7 },
    ],
  });
});

it('调整范围时重新核对任务和文档，取消后焦点回到原按钮', async () => {
  const { mount, read } = begin('BUILD_FAILED');
  const original = vi.mocked(api).getMockImplementation()!;
  const inspection = vi.fn().mockResolvedValue({
    documentReady: true,
    documentTitle: '结果统计',
    documentId: '13',
    documentRevisionId: '17',
    documentRevisionNumber: 3,
    reviewedTests: 2,
    embeddingRevisionId: '5',
    issues: [],
  });
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url.includes('document-options'))
      return { items: [{ id: '13', title: '结果统计' }], pageNum: 1, pageSize: 20, total: 1 };
    if (url.includes('release-preflight?')) return inspection();
    return original(url, options);
  });
  mount();
  await press('调整范围');
  await screen.findByLabelText('核对本批完整范围');
  await press('重新核对');
  await waitFor(() => expect(read).toHaveBeenCalledTimes(2));
  await press('取消');
  await waitFor(() => expect(screen.getByRole('button', { name: '调整范围' })).toHaveFocus());
  expect(mutation).not.toHaveBeenCalled();
});
