import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { MemoryRouter } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../shared/api';
import { SessionContext } from '../../shared/session';
import type { Session } from '../iam/types';
import { FeedbackKnowledgeWorkflow, type KnowledgeWorkflow } from './FeedbackKnowledgeWorkflow';
import type { IssueDetail } from './types';

// 只替换网络，保留实际弹窗、下拉、权限呈现和独立查询缓存。
vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

const issuePath = '/feedback/issues/9/knowledge-workflow';
const sourcePath = '/knowledge/sources/2';
const fact: NonNullable<KnowledgeWorkflow['fact']> = {
  objectId: '7',
  targetId: '39',
  kind: 'COLUMN',
};
const detail: IssueDetail = {
  issue: {
    id: '9',
    sourceId: '2',
    sourceName: '工业能耗验收库',
    origin: 'QUERY_KNOWLEDGE_GAP',
    status: 'IN_PROGRESS',
    assigneeId: '7',
    assigneeName: '反馈处理员',
    updatedAt: '2026-12-08T10:00:00Z',
  },
  version: 8,
  direction: 'KNOWLEDGE',
  canAssign: true,
  canReview: true,
  evidenceRestricted: false,
  question: {
    answerId: 'answer-9',
    question: '装配区的净能耗是多少？',
    supplement: null,
    executedAt: '2026-12-08T09:30:00Z',
    evidence: { title: '装配区能耗口径', revision: 1, fragment: 1, revisionId: '41' },
    scope: null,
    sql: null,
    incomplete: false,
  },
  latestReview: null,
  reports: [],
  activities: [],
};

const workflow: KnowledgeWorkflow = {
  route: 'GOVERNANCE',
  scopeVersion: 6,
  currentStep: 'DOCUMENT',
  canWork: true,
  canAssign: true,
  canReview: true,
  fact,
  factRevisionId: '74',
  documentId: '24',
  chapterIndex: 0,
  steps: [
    { code: 'GOVERNANCE', handlerId: '7', handlerName: '治理处理员', delegated: false },
    { code: 'DOCUMENT', handlerId: '7', handlerName: '章节处理员', delegated: true },
    { code: 'RELEASE', handlerId: '8', handlerName: '发布处理员', delegated: true },
    { code: 'VERIFY', handlerId: '7', handlerName: '复验处理员', delegated: false },
    { code: 'CLOSE', handlerId: '7', handlerName: '反馈处理员', delegated: false },
  ],
  checks: [],
};

const originalChapter = '按同一计量单位汇总带符号能耗。';
const confirmedDocument = {
  document: { id: '24', title: '装配区能耗口径' },
  revisionId: '41',
  content: {
    title: '装配区能耗口径',
    sections: [{ title: '净能耗', body: originalChapter }],
  },
  references: [{ sectionIndex: 0, target: fact, factRevisionId: '74' }],
};

const readyBasis = {
  documentRevisionId: '41',
  fingerprint: 'a'.repeat(64),
  blocker: null,
  changes: [],
};

const session: Session = {
  userId: '7',
  username: 'feedback-operator',
  displayName: '反馈处理员',
  version: 1,
  mustChangePassword: false,
  permissionCodes: ['feedback.process', 'knowledge.edit', 'knowledge.generate', 'governance.view'],
  securityVersion: '1',
};

beforeEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset().mockResolvedValue({ targetId: '9', version: 9 });
});

/**
 * 使用同一个真实组件展示服务端返回的阶段，允许用新响应回读已完成状态。
 */
function mount(current: KnowledgeWorkflow | null = workflow) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const refresh = vi.fn().mockResolvedValue(undefined);

  /**
   * 保留登录布局与查询边界，避免在测试里直接变更内部表单。
   */
  function view(next: KnowledgeWorkflow | null) {
    return (
      <ConfigProvider theme={{ token: { motion: false } }}>
        <App>
          <QueryClientProvider client={client}>
            <SessionContext.Provider value={session}>
              <MemoryRouter>
                <FeedbackKnowledgeWorkflow detail={detail} workflow={next} refresh={refresh} />
              </MemoryRouter>
            </SessionContext.Provider>
          </QueryClientProvider>
        </App>
      </ConfigProvider>
    );
  }

  const page = render(view(current));
  return { refresh, show: (next: KnowledgeWorkflow) => page.rerender(view(next)) };
}

/**
 * 通过用户可见的控件选择、搜索候选并验证本轮选项。
 */
async function choose(label: string, option: string, search?: string) {
  const input = await screen.findByRole('combobox', { name: label });
  fireEvent.mouseDown(input);
  if (search) {
    // 输入实名关键词时仍等待接口回读的候选。
    fireEvent.change(input, { target: { value: search } });
  }
  const item = await screen.findByText(option, { selector: '.ant-select-item-option-content' });
  await waitFor(() => expect(item).toBeVisible());
  fireEvent.click(item);
}

/**
 * 在业务弹窗内按真实名称找到确认按钮，兼容组件插入的中文间距。
 */
function confirm(dialogName: string, name: string | RegExp = /^确\s*认$/) {
  fireEvent.click(
    within(screen.getByRole('dialog', { name: dialogName })).getByRole('button', { name }),
  );
}

/**
 * 章节候选与原文共用固定来源，其余端点由用例分别返回。
 */
function chapterRead(path: string) {
  if (path === issuePath + '/document') return confirmedDocument;
  if (path.startsWith(issuePath + '/chapter-basis?')) return readyBasis;
  throw new Error('未预期的章节请求 ' + path);
}

/**
 * 初次归因使用权限允许的当前治理修订，不把无法读取的候选提交成对象。
 */
it('确认治理归因并绑定字段当前确认版本', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    expect(path).toBe(sourcePath + '/facts?pageSize=100');
    return {
      items: [
        { fact: null },
        { fact: { target: fact, revisionId: '74', label: '计量记录值' } },
        { fact: { target: { ...fact, targetId: '40' }, revisionId: '75', label: '计量单位' } },
      ],
    };
  });
  const page = mount(null);
  fireEvent.click(screen.getByRole('button', { name: '确认归因和对象' }));
  await choose('问题归因', '治理定义缺失或有误');
  await choose('治理对象', '计量记录值');
  fireEvent.change(screen.getByLabelText('核实根因'), {
    target: { value: '记录值的正负号含义未纳入治理。' },
  });
  fireEvent.change(screen.getByLabelText('核查依据'), {
    target: { value: '对账原始计量记录后确认。' },
  });
  confirm('核查并确认归因');

  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    issuePath + '/reviews',
    'POST',
    {
      route: 'GOVERNANCE',
      review: {
        expectedVersion: 8,
        rootCause: '记录值的正负号含义未纳入治理。',
        basis: '对账原始计量记录后确认。',
      },
      fact,
      factRevisionId: '74',
    },
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 按原问定位不同的实际修订章节时，先明确会撤回的环节，再确认保留的协查。
 */
it('切换到原问引用的章节，确认撤回环节并选择保留核查', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    // 查询及定向回读都只返回本事项数据源的文档。
    if (path.startsWith(sourcePath + '/documents/from-revision?')) {
      expect(path).toContain('revisionId=41');
      return confirmedDocument.document;
    }
    if (path.startsWith(sourcePath + '/documents?')) {
      return { items: [confirmedDocument.document, { id: '27', title: '原修订目标' }] };
    }
    if (path === sourcePath + '/documents/27') {
      return {
        ...confirmedDocument,
        revisionId: '42',
        content: { sections: [{ title: '旧章节' }] },
      };
    }
    if (path === sourcePath + '/documents/24') return confirmedDocument;
    throw new Error('未预期的文档请求 ' + path);
  });
  const page = mount({
    ...workflow,
    route: 'KNOWLEDGE',
    documentId: '27',
    checks: [
      {
        id: 15,
        scope: '核对计量日期',
        handlerName: '源负责人',
        requiredStep: 'DOCUMENT',
        state: 'OPEN',
        canSubmit: false,
      },
      {
        id: 16,
        scope: '查看已废弃的旧样表',
        handlerName: '源负责人',
        requiredStep: null,
        state: 'OPEN',
        canSubmit: false,
      },
    ],
  });
  fireEvent.click(screen.getByRole('button', { name: '更新核查结论' }));
  await waitFor(() =>
    expect(api).toHaveBeenCalledWith(sourcePath + '/documents/from-revision?revisionId=41'),
  );
  await choose('同源知识文档', '装配区能耗口径（原问引用）');
  await choose('修订章节', '净能耗');
  fireEvent.change(screen.getByLabelText('核查依据'), {
    target: { value: '原问固定依据显示计量边界位于净能耗一节。' },
  });
  fireEvent.click(screen.getByRole('checkbox', { name: '查看已废弃的旧样表' }));
  confirm('核查并确认归因');

  const warningText = await screen.findByText('受影响的环节分派将撤回，原办理记录保留在事项历史。');
  const warning = within(warningText.closest<HTMLElement>('[role="dialog"]')!);
  expect(warning.getByText('发布生效 · 发布处理员')).toBeInTheDocument();
  expect(warning.queryByText('修正治理 · 治理处理员')).not.toBeInTheDocument();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(warning.getByRole('button', { name: /^(OK|确\s*认)$/ }));
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    issuePath + '/reviews',
    'POST',
    expect.objectContaining({
      route: 'KNOWLEDGE',
      documentId: '24',
      documentRevisionId: '41',
      chapterIndex: 0,
      carryCheckIds: [15],
    }),
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 环节分派仅接受当前以后可分派的动作，资格变化时保留当前办理安排。
 */
it('搜索发布办理人，资格冲突后重新分派同一环节', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    expect(path).toMatch(/^\/feedback\/assignees\?/);
    const failureLookup = path.includes('keyword=');
    return { items: failureLookup ? [{ id: '12', displayName: '发布值班员' }] : [] };
  });
  vi.mocked(mutation).mockRejectedValueOnce(new ApiError(409005, '所选人员尚不具备该环节的权限'));
  const page = mount();
  fireEvent.click(screen.getByRole('button', { name: '分派环节' }));
  await choose('办理环节', '发布生效');
  await choose('办理人', '发布值班员', '发布');
  confirm('分派环节');

  expect(await screen.findByText('所选人员尚不具备该环节的权限')).toBeInTheDocument();
  expect(page.refresh).not.toHaveBeenCalled();
  expect(screen.getByRole('dialog', { name: '分派环节' })).toHaveTextContent('发布值班员');
  confirm('分派环节');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/assignments',
    'POST',
    { expectedVersion: 8, step: 'RELEASE', handlerId: '12' },
    'feedback.assign',
    expect.any(String),
  );
  expect(vi.mocked(mutation).mock.calls[0][4]).not.toBe(vi.mocked(mutation).mock.calls[1][4]);
});

/**
 * 主办理人发出带前置条件的补充核查，受派人按该条核查提交结论。
 */
it('安排发布前补充核查并回读受派人提交的结论', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    expect(path).toMatch(/^\/feedback\/assignees\?/);
    return { items: [{ id: '12', displayName: '计量核查员' }] };
  });
  const page = mount();
  fireEvent.click(screen.getByRole('button', { name: '新增补充核查' }));
  await choose('核查办理人', '计量核查员');
  await choose('结果用途', '发布生效前核齐');
  fireEvent.change(screen.getByLabelText('核查范围'), {
    target: { value: '确认原问日期的源计量单位。' },
  });
  confirm('新增补充核查');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/checks',
    'POST',
    {
      expectedVersion: 8,
      handlerId: '12',
      requiredStep: 'RELEASE',
      scope: '确认原问日期的源计量单位。',
    },
    'feedback.process',
    expect.any(String),
  );

  const assignedCheck = {
    id: 15,
    scope: '确认原问日期的源计量单位。',
    handlerName: '计量核查员',
    requiredStep: 'RELEASE' as const,
    state: 'OPEN',
    canSubmit: true,
  };
  page.show({ ...workflow, canReview: false, checks: [assignedCheck] });
  fireEvent.click(screen.getByRole('button', { name: '提交核查结论' }));
  fireEvent.change(screen.getByLabelText('核查结论和依据'), {
    target: { value: '源计量记录均使用 kWh。' },
  });
  confirm('提交核查结论');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledTimes(2));
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/checks/15/results',
    'POST',
    {
      expectedVersion: 8,
      reason: '源计量记录均使用 kWh。',
    },
    'feedback.process',
    expect.any(String),
  );
  page.show({
    ...workflow,
    checks: [
      { ...assignedCheck, state: 'SUBMITTED', canSubmit: false, result: '源计量记录均使用 kWh。' },
      { id: 16, requiredStep: null, handlerName: '辅助核查员', state: 'OPEN', canSubmit: false },
    ],
  });
  expect(screen.getByText('源计量记录均使用 kWh。')).toBeVisible();
  expect(screen.getByText('核查范围受限')).toBeVisible();
  expect(screen.queryByRole('button', { name: '提交核查结论' })).not.toBeInTheDocument();
});

/**
 * 网络回包不明时按原命令重查，建议返回后仍需人工选择采纳。
 */
it('重试生成并按原文修订采纳核对后的模型建议', async () => {
  let polls = 0;
  const proposed = '保留正负符号并按计量单位汇总净值。';
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === issuePath + '/suggestions/task-1') {
      // 首次仍在排队，随后实际完成。
      polls++;
      return polls === 1
        ? { state: 'QUEUED', changes: [] }
        : { state: 'SUCCEEDED', changes: [{ proposed: { title: '净能耗', body: proposed } }] };
    }
    return chapterRead(path);
  });
  vi.mocked(mutation)
    .mockRejectedValueOnce(new Error('暂时无法核实生成请求'))
    .mockResolvedValueOnce({ targetId: 'task-1', version: 1 });
  const page = mount();
  fireEvent.click(screen.getByRole('button', { name: '修订知识章节' }));
  const editor = await screen.findByRole('textbox', { name: '修订正文' });
  fireEvent.change(editor, { target: { value: '先保留人工核对稿。' } });
  const generate = screen.getByRole('button', { name: '生成更新建议' });
  await waitFor(() => expect(generate).toBeEnabled());
  fireEvent.click(generate);
  expect(await screen.findByText('暂时无法核实生成请求')).toBeInTheDocument();
  fireEvent.click(generate);

  const fillSuggestion = await screen.findByRole('button', { name: '填入建议' }, { timeout: 3500 });
  expect(editor).toHaveValue('先保留人工核对稿。');
  fireEvent.click(fillSuggestion);
  expect(editor).toHaveValue(proposed);
  expect(vi.mocked(mutation).mock.calls[1]).toEqual(vi.mocked(mutation).mock.calls[0]);
  expect(mutation).toHaveBeenNthCalledWith(
    1,
    issuePath + '/suggestions?scopeVersion=6&revision=41',
    'POST',
    undefined,
    'knowledge.generate',
    expect.any(String),
  );

  fireEvent.click(screen.getByRole('checkbox', { name: '已核对修订正文与治理依据' }));
  confirm('修订知识章节', '确认章节修订');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/suggestions/task-1/adoptions',
    'POST',
    { scopeVersion: 6, documentRevisionId: '41', body: proposed },
    'knowledge.edit',
    expect.any(String),
  );
});

/**
 * 模型明确失败或结果暂不可读时，仍可提交独立的人工草稿。
 */
it.each([
  { resultFailed: true, notice: '建议生成未完成，可继续手工修订' },
  { resultFailed: false, notice: '服务暂时不可用，请稍后重试' },
])('模型建议不可用时继续手工核对（$notice）', async ({ resultFailed, notice }) => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === issuePath + '/suggestions/task-2') {
      if (!resultFailed) throw new ApiError(503001, notice);
      return { state: 'FAILED', changes: [] };
    }
    return chapterRead(path);
  });
  vi.mocked(mutation).mockResolvedValueOnce({ targetId: 'task-2', version: 1 });
  const page = mount();
  fireEvent.click(screen.getByRole('button', { name: '修订知识章节' }));
  const generate = await screen.findByRole('button', { name: '生成更新建议' });
  await waitFor(() => expect(generate).toBeEnabled());
  fireEvent.click(generate);
  expect(await screen.findByText(notice)).toBeInTheDocument();
  fireEvent.change(screen.getByRole('textbox', { name: '修订正文' }), {
    target: { value: '单独按原始读数核对净能耗。' },
  });
  fireEvent.click(screen.getByRole('checkbox', { name: '已核对修订正文与治理依据' }));
  confirm('修订知识章节', '确认章节修订');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/chapter-drafts',
    'POST',
    { scopeVersion: 6, documentRevisionId: '41', body: '单独按原始读数核对净能耗。' },
    'knowledge.edit',
    expect.any(String),
  );
});

/**
 * 进入发布前保留后台给出的确认阻断，条件齐备后保持发布入口及结案回看。
 */
it('文档先正式确认再进入发布，结案后收起办理动作', async () => {
  vi.mocked(mutation).mockRejectedValueOnce(new ApiError(409005, '请先确认已修订的章节版本'));
  const page = mount();
  expect(screen.getByRole('link', { name: '核对并确认文档' })).toHaveAttribute(
    'href',
    '/knowledge/24?source=2',
  );
  fireEvent.click(screen.getByRole('button', { name: '进入发布' }));
  expect(await screen.findByText('请先确认已修订的章节版本')).toBeInTheDocument();
  expect(page.refresh).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '进入发布' }));
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/advancements',
    'POST',
    { expectedVersion: 8 },
    'feedback.process',
    expect.any(String),
  );

  page.show({ ...workflow, currentStep: 'RELEASE' });
  expect(screen.getByRole('link', { name: '发布与版本' })).toHaveAttribute(
    'href',
    '/releases?source=2',
  );
  page.show({ ...workflow, currentStep: 'CLOSE', canReview: false });
  expect(screen.queryByRole('button', { name: '分派环节' })).not.toBeInTheDocument();
  page.show({
    ...workflow,
    currentStep: 'DONE',
    canWork: false,
    canReview: false,
    canAssign: false,
  });
  expect(screen.getByRole('heading', { name: '已办结' })).toBeInTheDocument();
  expect(screen.queryByRole('link', { name: '发布与版本' })).not.toBeInTheDocument();
});

/**
 * 依据读取中断时可原地重试，放行前仍须处理后来失效的跨表关联。
 */
it('核对读取恢复后定位待复核的关联，再次核对时保留已选章节', async () => {
  let reads = 0;
  const relation = { objectId: '8', targetId: '53', kind: 'RELATION' };
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith(sourcePath + '/affected-documents?'))
      return { items: [confirmedDocument.document] };
    if (path === sourcePath + '/documents/24') {
      return {
        ...confirmedDocument,
        content: {
          ...confirmedDocument.content,
          sections: [
            ...confirmedDocument.content.sections,
            { title: '其他未引用计量值的章节', body: '另表说明。' },
          ],
        },
      };
    }
    if (path.startsWith(issuePath + '/chapter-basis?')) {
      // 首次读取失败，复核成功后模拟提交时治理关联重新进入待复核。
      reads++;
      if (reads === 1) throw new ApiError(503001, '依据读取暂不可用');
      if (reads === 2) return readyBasis;
      return {
        ...readyBasis,
        fingerprint: null,
        blocker: { target: relation, label: '计量区域关联', reason: '跨表关联需要重新审核。' },
      };
    }
    throw new Error('未预期的章节请求 ' + path);
  });
  vi.mocked(mutation).mockRejectedValueOnce(new ApiError(409301, '提交前治理依据已变化'));
  const page = mount({ ...workflow, currentStep: 'GOVERNANCE' });
  fireEvent.click(screen.getByRole('button', { name: '核对受影响文档' }));
  await choose('同源知识文档', '装配区能耗口径');
  await choose('修订章节', '净能耗');
  expect(screen.queryByText('其他未引用计量值的章节')).not.toBeInTheDocument();
  expect(await screen.findByText('服务暂时不可用，请稍后重试')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '重新核对' }));
  const impact = within(screen.getByRole('dialog', { name: '核对受影响文档' }));
  await waitFor(() => expect(impact.getByRole('button', { name: /^确\s*认$/ })).toBeEnabled());
  confirm('核对受影响文档');

  expect(await impact.findByText('计量区域关联需先核对')).toBeInTheDocument();
  expect(impact.getByRole('link', { name: '打开治理条目' })).toHaveAttribute(
    'href',
    '/governance/8?source=2&entry=table&section=relations&candidate=53',
  );
  expect(impact.getByRole('combobox', { name: '修订章节' }).closest('[title]')).toHaveAttribute(
    'title',
    '净能耗',
  );
  expect(impact.getByRole('button', { name: /^确\s*认$/ })).toBeDisabled();
  expect(page.refresh).not.toHaveBeenCalled();
});

/**
 * 确认间隙已有更新时，界面展示新旧引用差异并要求再次人工核对。
 */
it('依据版本冲突后清空确认，以刷新后的版本重新提交', async () => {
  let latest = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === issuePath + '/document') {
      return latest ? { ...confirmedDocument, revisionId: '42' } : confirmedDocument;
    }
    if (path.startsWith(issuePath + '/chapter-basis?')) {
      const revision = latest ? '42' : '41';
      return {
        ...readyBasis,
        documentRevisionId: revision,
        fingerprint: (latest ? 'b' : 'a').repeat(64),
        changes: [
          {
            target: fact,
            label: '新区域说明',
            previousRevisionId: null,
            currentRevisionId: latest ? '91' : '90',
          },
          {
            target: { ...fact, targetId: '55' },
            label: '旧映射表',
            previousRevisionId: '80',
            currentRevisionId: null,
          },
        ],
      };
    }
    throw new Error('未预期的章节请求 ' + path);
  });
  vi.mocked(mutation).mockImplementationOnce(async () => {
    // 另一个办理人已保存新文档及治理依据，旧核对不能覆盖。
    latest = true;
    throw new ApiError(409301, '章节治理依据已变化，请重新核对');
  });
  const page = mount();
  fireEvent.click(screen.getByRole('button', { name: '修订知识章节' }));
  expect(await screen.findByText('旧映射表 · 80 → 移除')).toBeInTheDocument();
  expect(screen.getByText('新区域说明 · 新增 → 90')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('checkbox', { name: '只更新治理依据' }));
  fireEvent.click(screen.getByRole('checkbox', { name: '已核对新的治理依据' }));
  confirm('修订知识章节', '确认更新依据');

  expect(await screen.findByText('章节治理依据已变化，请重新核对')).toBeInTheDocument();
  expect(await screen.findByText('新区域说明 · 新增 → 91')).toBeInTheDocument();
  const checked = screen.getByRole('checkbox', { name: '已核对新的治理依据' });
  expect(checked).not.toBeChecked();
  expect(screen.getByRole('button', { name: '确认更新依据' })).toBeDisabled();
  fireEvent.click(checked);
  confirm('修订知识章节', '确认更新依据');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/chapter-drafts',
    'POST',
    { scopeVersion: 6, documentRevisionId: '42', basisFingerprint: 'b'.repeat(64) },
    'knowledge.edit',
    expect.any(String),
  );
});
