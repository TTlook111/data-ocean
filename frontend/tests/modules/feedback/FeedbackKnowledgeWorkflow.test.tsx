import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { useState } from 'react';
import { MemoryRouter } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { controlAccessibility } from '../../../src/shared/controlAccessibility';
import { SessionContext } from '../../../src/shared/session';
import type { Session } from '../../../src/shared/contracts';
import { FeedbackKnowledgeWorkflow } from '../../../src/modules/feedback/FeedbackKnowledgeWorkflow';
import type { IssueDetail, KnowledgeWorkflow } from '../../../src/modules/feedback/types';

// 只替换网络，保留实际弹窗、下拉、权限呈现和独立查询缓存。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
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
/** 知识归因直接办理已确认的章节，草稿和确认都带本章地址。 */
const chapterAddress = { documentId: '24', chapterIndex: 0 };
const directWorkflow: KnowledgeWorkflow = {
  ...workflow,
  route: 'KNOWLEDGE',
  chapters: [
    {
      ...chapterAddress,
      title: '装配区能耗口径',
      sectionTitle: '净能耗',
      baselineRevisionId: '41',
      confirmedRevisionId: null,
      bindingId: null,
    },
  ],
};

/**
 * 从事项进入发布核对，取消时停留在影响清单，随后可重新打开并关联原发布结果。
 */
it('发布核对取消后保留原清单，关联生效版本后回到办理页', async () => {
  const publishedChapter = { ...directWorkflow.chapters![0], confirmedRevisionId: '42' };
  vi.mocked(api).mockImplementation(async (path) => {
    // 模拟知识模块已生效，反馈此时只补登记正式绑定。
    if (path === sourcePath + '/documents/24') {
      return { document: { id: '24', confirmedRevisionId: '42' } };
    }
    if (path.startsWith(sourcePath + '/releases?documentId=24')) {
      return {
        items: [{ id: 'task-24', version: 4, documentRevisionId: '42', status: 'PUBLISHED' }],
      };
    }
    if (path === sourcePath + '/releases/task-24/publication') {
      return { state: 'PUBLISHED', active: { id: 'binding-24', batchId: null } };
    }
    throw new Error('未预期的发布读取 ' + path);
  });
  const page = mount({ ...directWorkflow, currentStep: 'RELEASE', chapters: [publishedChapter] });
  fireEvent.click(screen.getByRole('button', { name: '核对并发布' }));
  const open = screen.getByRole('button', { name: '核对并发布' });
  fireEvent.click(open);
  const dialog = within(await screen.findByRole('dialog', { name: '核对发布范围' }));
  fireEvent.click(dialog.getByRole('button', { name: '关闭' }));
  await waitFor(() => expect(screen.queryByRole('dialog', { name: '核对发布范围' })).toBeNull());
  expect(open).toBeVisible();

  fireEvent.click(open);
  const reopened = within(await screen.findByRole('dialog', { name: '核对发布范围' }));
  await reopened.findByRole('button', { name: '关联生效版本' });
  fireEvent.click(reopened.getByRole('checkbox', { name: '已核对受影响内容和原问题的覆盖范围' }));
  fireEvent.click(reopened.getByRole('button', { name: '关联生效版本' }));
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  await waitFor(() => expect(screen.queryByRole('button', { name: '返回事项 #9' })).toBeNull());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/9/knowledge-results',
    'POST',
    expect.objectContaining({ bindingIds: ['binding-24'] }),
    'feedback.process',
    expect.any(String),
  );
});
const confirmedDocument = {
  document: { id: '24', title: '装配区能耗口径', version: 8, headRevisionId: '41' },
  revisionId: '41',
  history: [{ id: '41', number: 1 }],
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
  permissionCodes: [
    'feedback.process',
    'knowledge.edit',
    'knowledge.generate',
    'governance.view',
    'governance.edit',
    'governance.confirm',
  ],
  securityVersion: '1',
};

/**
 * 重置知识修订的读写替身，确保每次办理使用本轮回执。
 */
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
  const onAction = vi.fn();

  /**
   * 测试与详情页一样，从任务表选中任务并切换实际办理入口。
   */
  function Workstation({
    next,
  }: {
    /** 模拟服务端在一次办理后返回的新事项状态。 */
    next: KnowledgeWorkflow | null;
  }) {
    const [taskId, selectTask] = useState<string>();
    return (
      <FeedbackKnowledgeWorkflow
        detail={
          next
            ? {
                ...detail,
                latestReview: {
                  version: 7,
                  action: 'REVIEWED',
                  actor: '反馈处理员',
                  assignee: null,
                  direction: null,
                  note: '现场核对并确认治理归因。',
                  rootCause: null,
                  occurredAt: detail.issue.updatedAt,
                },
              }
            : detail
        }
        workflow={next}
        refresh={refresh}
        onAction={onAction}
        taskId={taskId}
        onSelectTask={selectTask}
      />
    );
  }

  /**
   * 保留登录布局与查询边界，避免在测试里直接变更内部表单。
   */
  function view(next: KnowledgeWorkflow | null) {
    return (
      <ConfigProvider {...controlAccessibility} theme={{ token: { motion: false } }}>
        <App>
          <QueryClientProvider client={client}>
            <SessionContext.Provider value={session}>
              <MemoryRouter>
                <Workstation next={next} />
              </MemoryRouter>
            </SessionContext.Provider>
          </QueryClientProvider>
        </App>
      </ConfigProvider>
    );
  }

  const page = render(view(current));
  return { refresh, onAction, show: (next: KnowledgeWorkflow) => page.rerender(view(next)) };
}

/**
 * 外部修复明确区分已移交、接手和登记实际生效。
 */
it('系统缺陷先登记移交，接手确认后再登记修复结果', async () => {
  const active: KnowledgeWorkflow = {
    ...workflow,
    route: 'TECHNICAL',
    currentStep: 'HANDOFF',
    documentId: null,
  };
  const page = mount(active);
  fireEvent.click(screen.getByRole('button', { name: '记录移交' }));
  fireEvent.change(screen.getByLabelText('接手团队'), { target: { value: '查询运维' } });
  fireEvent.change(screen.getByLabelText('交接依据或工单号'), { target: { value: 'IT-9' } });
  confirm('记录移交与接手');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/handoffs',
    'POST',
    { expectedVersion: 8, team: '查询运维', reference: 'IT-9', accepted: false },
    'feedback.process',
    expect.any(String),
  );

  page.show({
    ...active,
    handoffPending: true,
    handoff: { team: '查询运维', reference: 'IT-9', accepted: false },
  });
  expect(screen.getByRole('heading', { name: '等待接手确认' })).toBeVisible();
  expect(screen.getByText('查询运维')).toBeVisible();
  expect(screen.queryByRole('button', { name: '登记修复结果' })).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '更新交接记录' }));
  expect(screen.getByLabelText('接手团队')).toHaveValue('查询运维');
  fireEvent.click(screen.getByRole('checkbox', { name: '接手方已经确认' }));
  confirm('记录移交与接手');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledTimes(2));
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/handoffs',
    'POST',
    { expectedVersion: 8, team: '查询运维', reference: 'IT-9', accepted: true },
    'feedback.process',
    expect.any(String),
  );
  page.show({ ...active, currentStep: 'EXTERNAL_WAIT' });
  expect(screen.getByRole('heading', { name: '等待外部修复生效' })).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '登记修复结果' }));
  expect(page.onAction).toHaveBeenLastCalledWith('result');
  page.show({ ...active, route: 'SOURCE_DATA', currentStep: 'EXTERNAL_WAIT' });
  fireEvent.click(screen.getByRole('button', { name: '登记修复结果' }));
  expect(page.onAction).toHaveBeenLastCalledWith('source');
});

/**
 * 复用生效版本与说明结案各有自己的后续动作。
 */
it('已有覆盖版本进入关联核对，预期行为进入说明结案', () => {
  const page = mount({ ...workflow, route: 'EXISTING', currentStep: 'EXISTING' });
  fireEvent.click(screen.getByRole('button', { name: '核对已生效版本' }));
  expect(page.onAction).toHaveBeenLastCalledWith('knowledge');
  expect(screen.queryByRole('button', { name: '修订知识章节' })).not.toBeInTheDocument();
  page.show({ ...workflow, route: 'EXPECTED', currentStep: 'EXPLAIN', canAssign: false });
  fireEvent.click(screen.getByRole('button', { name: '说明并结案' }));
  expect(page.onAction).toHaveBeenLastCalledWith('explain');
});

/**
 * 跨方向变更前允许撤回确认，已编辑的核查依据仍留在当前工作区。
 */
it('从已有生效版本切到系统缺陷，取消确认保留选择和核查依据', async () => {
  mount({ ...workflow, route: 'EXISTING', currentStep: 'EXISTING' });
  fireEvent.click(screen.getByRole('button', { name: '更新核查结论' }));
  // 等表单回填原办理路线后再切换，避免抢在首次渲染前选择。
  fireEvent.click(await screen.findByRole('button', { name: '更改归因' }));
  fireEvent.click(screen.getByRole('button', { name: '系统缺陷' }));
  const basis = '生效版本覆盖统计口径，但原问题仍反复要求补充范围。';
  fireEvent.change(await screen.findByLabelText('核查结论与依据'), { target: { value: basis } });
  fireEvent.click(screen.getByRole('button', { name: '确认归因' }));

  // 在同一确认框核对新旧值，取消不会触发办理命令。
  const dialog = within(await screen.findByRole('dialog', { name: '确认归因变更' }));
  await waitFor(() => {
    // 等待确认框展开，原值和目标值应同时可见。
    expect(dialog.getByText('已有生效版本覆盖原问题')).toBeVisible();
    expect(dialog.getByText('系统缺陷')).toBeVisible();
  });
  fireEvent.click(dialog.getByRole('button', { name: /取\s*消/ }));
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  expect(screen.getByText('系统缺陷')).toBeVisible();
  expect(screen.getByLabelText('核查结论与依据')).toHaveValue(basis);
  expect(mutation).not.toHaveBeenCalled();
});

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
function chapterRead(path: string, saved = false) {
  if (path.startsWith(issuePath + '/document?')) {
    return saved
      ? {
          ...confirmedDocument,
          revisionId: '42',
          document: { ...confirmedDocument.document, version: 9 },
        }
      : confirmedDocument;
  }
  if (path.startsWith(issuePath + '/chapter-basis?')) return readyBasis;
  throw new Error('未预期的章节请求 ' + path);
}

/**
 * 初次归因使用权限允许的当前治理修订，不把无法读取的候选提交成对象。
 */
it('确认治理归因并绑定字段当前确认版本', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    expect(path).toBe(issuePath + '/governance-candidates');
    return [
      {
        target: fact,
        revisionId: '74',
        label: '计量记录值',
        basis: 'CITED',
        matchedText: '净能耗',
        previousRevisionId: '70',
      },
    ];
  });
  const page = mount(null);
  fireEvent.click(screen.getByRole('button', { name: '核查并确认归因' }));
  fireEvent.click(screen.getByRole('button', { name: '治理定义缺失或有误' }));
  expect(
    await screen.findByText('引用章节说明 · 净能耗 · 历史修订 #70 · 当前确认修订 #74'),
  ).toBeVisible();
  fireEvent.click(await screen.findByRole('radio', { name: /计量记录值/ }));
  fireEvent.change(await screen.findByLabelText('核查结论与依据'), {
    target: { value: '对账原始计量记录后确认。' },
  });
  fireEvent.click(screen.getByRole('button', { name: '确认归因和对象' }));

  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    issuePath + '/reviews',
    'POST',
    {
      route: 'GOVERNANCE',
      review: {
        expectedVersion: 8,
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
  fireEvent.click(await screen.findByRole('radio', { name: /装配区能耗口径/ }));
  // 换文档后等本次修订加载，避免打开上一份文档的章节选项。
  expect(await screen.findByText('原问引用 r1 · 当前可修订 r1')).toBeVisible();
  await choose('修订章节', '净能耗');
  fireEvent.change(await screen.findByLabelText('核查结论与依据'), {
    target: { value: '原问固定依据显示计量边界位于净能耗一节。' },
  });
  fireEvent.click(screen.getByRole('checkbox', { name: '查看已废弃的旧样表' }));
  fireEvent.click(screen.getByRole('button', { name: '确认归因和对象' }));

  const warningText = await screen.findByText('受影响的环节分派将撤回，原办理记录保留在事项历史。');
  const warning = within(warningText.closest<HTMLElement>('[role="dialog"]')!);
  await waitFor(() => {
    // 模态框完成打开动画后核对同一份归因差异与保留任务。
    expect(warning.getByText('原归因')).toBeVisible();
    expect(warning.getByText('新归因')).toBeVisible();
    expect(warning.getByText(/继续保留的关联任务.*#15/)).toBeVisible();
  });
  expect(warning.getByText('发布生效 · 发布处理员')).toBeInTheDocument();
  expect(warning.queryByText('修正治理 · 治理处理员')).not.toBeInTheDocument();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(warning.getByRole('button', { name: '确认变更' }));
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
 * 发布前可在受影响章节清单只退回所选确认，保留同文档的其他章节。
 */
it('撤回指定的待发布章节确认', async () => {
  mount({
    ...workflow,
    currentStep: 'RELEASE',
    canReopenChapter: true,
    chapters: [
      {
        documentId: '24',
        chapterIndex: 0,
        title: '装配区能耗口径',
        sectionTitle: '净能耗',
        baselineRevisionId: '41',
        confirmedRevisionId: '42',
        bindingId: null,
      },
      {
        documentId: '24',
        chapterIndex: 1,
        title: '装配区能耗口径',
        sectionTitle: '计量时间',
        baselineRevisionId: '41',
        confirmedRevisionId: '42',
        bindingId: null,
      },
    ],
  });
  fireEvent.click(screen.getByRole('button', { name: '核对并发布' }));
  const row = screen.getByRole('row', { name: /净能耗/ });
  fireEvent.click(within(row).getByRole('button', { name: '撤回确认' }));
  confirm('撤回章节确认', '撤回确认');
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      issuePath + '/chapter-reopenings',
      'POST',
      { expectedVersion: 8, documentId: '24', chapterIndex: 0, revisionId: '42' },
      'feedback.process',
      expect.any(String),
    ),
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
  fireEvent.click(screen.getByRole('button', { name: '新增关联任务' }));
  fireEvent.click(await screen.findByRole('menuitem', { name: '补充核查' }));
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
  fireEvent.click(screen.getByRole('button', { name: '补充核查 · 任务 #15' }));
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
 * 确认指标时沿用原有技术规则，仅修订绑定对象的业务规则说明。
 */
it('原位修订指标候选并重试读取失败', async () => {
  const current = {
    ...workflow,
    currentStep: 'GOVERNANCE',
    fact: { objectId: '7', kind: 'METRIC', targetId: '53' },
  } as const;
  const path = '/governance/sources/2/objects/7/candidates/53';
  const definition = {
    name: '净能耗',
    meaning: '业务日净值',
    rule: '旧规则',
    usage: '工业区',
    metricRules: { unitMode: 'COLUMN' },
  };
  vi.mocked(api)
    .mockRejectedValueOnce(new Error('暂时无法核对治理定义'))
    .mockResolvedValue({ id: '53', version: 4, definition });
  const page = mount(current);
  fireEvent.click(screen.getByRole('button', { name: '修改治理条目' }));
  await screen.findByText('暂时无法核对治理定义');
  fireEvent.click(screen.getByRole('button', { name: '重新加载' }));
  const editor = await screen.findByLabelText('修订后的治理定义');
  fireEvent.change(editor, { target: { value: '同日同区同单位求净值' } });
  confirm('修改治理条目', '确认治理修订');
  await waitFor(() => expect(page.refresh).toHaveBeenCalled());
  expect(api).toHaveBeenCalledWith(path, {
    method: 'PUT',
    body: expect.objectContaining({
      version: 4,
      action: 'CONFIRM',
      ...definition,
      rule: '同日同区同单位求净值',
    }),
  });
  expect(mutation).toHaveBeenCalledWith(
    issuePath + '/advancements',
    'POST',
    { expectedVersion: 8 },
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 必要核查取消后，通过原位待办接续同一范围，主环节保持受阻。
 */
it('取消必要核查后由反馈负责人接续原影响', async () => {
  vi.mocked(api).mockResolvedValue({ items: [{ id: '12', displayName: '接续处理员' }] });
  const check = {
    id: 15,
    scope: '核对计量日期',
    handlerName: '源负责人',
    requiredStep: 'DOCUMENT' as const,
    state: 'OPEN',
    canSubmit: false,
    canCancel: true,
  };
  const page = mount({ ...workflow, canWork: false, checks: [check] });
  fireEvent.click(screen.getByRole('button', { name: '查看任务 #15' }));
  fireEvent.click(screen.getByRole('button', { name: '取消关联任务' }));
  fireEvent.change(screen.getByLabelText('取消原因'), { target: { value: '原办理人无法继续' } });
  confirm('取消关联任务', '确认取消');
  await waitFor(() => expect(page.refresh).toHaveBeenCalled());
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/checks/15/cancellations',
    'POST',
    {
      expectedVersion: 8,
      status: 'CANCELLED',
      reason: '原办理人无法继续',
      remainingImpact: '核对计量日期',
      remainingImpactCovered: false,
    },
    'feedback.process',
    expect.any(String),
  );
  page.show({
    ...workflow,
    canWork: false,
    checks: [{ ...check, state: 'CANCELLED', canCancel: false, hasRemainingImpact: true }],
  });
  fireEvent.click(await screen.findByRole('button', { name: '安排剩余影响' }));
  await choose('核查办理人', '接续处理员');
  confirm('安排剩余影响', '确认接续');
  await waitFor(() =>
    expect(mutation).toHaveBeenLastCalledWith(
      issuePath + '/checks',
      'POST',
      expect.objectContaining({
        handlerId: '12',
        requiredStep: 'DOCUMENT',
        scope: '核对计量日期',
        replacesCheckId: 15,
      }),
      'feedback.process',
      expect.any(String),
    ),
  );
});

/**
 * 网络回包不明时按原命令重查，建议返回后仍需人工选择采纳。
 */
it('重试生成并按原文修订采纳核对后的模型建议', async () => {
  let polls = 0;
  let saved = false;
  const proposed = '保留正负符号并按计量单位汇总净值。';
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === issuePath + '/suggestions/task-1') {
      // 首次仍在排队，随后实际完成。
      polls++;
      return polls === 1
        ? { state: 'QUEUED', changes: [] }
        : { state: 'SUCCEEDED', changes: [{ proposed: { title: '净能耗', body: proposed } }] };
    }
    return chapterRead(path, saved);
  });
  vi.mocked(mutation)
    .mockRejectedValueOnce(new Error('暂时无法核实生成请求'))
    .mockResolvedValueOnce({ targetId: 'task-1', version: 1 })
    .mockImplementation(async (path) => {
      if (path.endsWith('/adoptions')) saved = true;
      return { targetId: '24', version: 9 };
    });
  const page = mount(directWorkflow);
  fireEvent.click(screen.getByRole('button', { name: '修订知识章节' }));
  fireEvent.click(await screen.findByRole('button', { name: '手工修订' }));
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
    issuePath + '/suggestions?scopeVersion=6&revision=41&documentId=24&chapterIndex=0',
    'POST',
    undefined,
    'knowledge.generate',
    expect.any(String),
  );

  fireEvent.click(screen.getByRole('checkbox', { name: '已核对修订正文与治理依据' }));
  confirm('修订知识章节', '确认章节修订');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    issuePath + '/suggestions/task-1/adoptions',
    'POST',
    { scopeVersion: 6, documentRevisionId: '41', ...chapterAddress, body: proposed },
    'knowledge.edit',
    expect.any(String),
  );
  expect(mutation).toHaveBeenLastCalledWith(
    issuePath + '/chapter-confirmations',
    'POST',
    { expectedVersion: 8, ...chapterAddress, revisionId: '42' },
    'feedback.process',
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
  let saved = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === issuePath + '/suggestions/task-2') {
      if (!resultFailed) throw new ApiError(503001, notice);
      return { state: 'FAILED', changes: [] };
    }
    return chapterRead(path, saved);
  });
  vi.mocked(mutation)
    .mockResolvedValueOnce({ targetId: 'task-2', version: 1 })
    .mockImplementation(async (path) => {
      if (path.endsWith('/chapter-drafts')) saved = true;
      return { targetId: '24', version: 9 };
    });
  const page = mount(directWorkflow);
  fireEvent.click(screen.getByRole('button', { name: '修订知识章节' }));
  const generate = await screen.findByRole('button', { name: '生成更新建议' });
  await waitFor(() => expect(generate).toBeEnabled());
  fireEvent.click(generate);
  expect(await screen.findByText(notice)).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '手工修订' }));
  fireEvent.change(screen.getByRole('textbox', { name: '修订正文' }), {
    target: { value: '单独按原始读数核对净能耗。' },
  });
  fireEvent.click(screen.getByRole('checkbox', { name: '已核对修订正文与治理依据' }));
  confirm('修订知识章节', '确认章节修订');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    issuePath + '/chapter-drafts',
    'POST',
    {
      scopeVersion: 6,
      documentRevisionId: '41',
      ...chapterAddress,
      body: '单独按原始读数核对净能耗。',
    },
    'knowledge.edit',
    expect.any(String),
  );
});

/**
 * 缺少章节清单时没有旧跳转入口，正式发布从已确认的范围进入。
 */
it('缺少本轮章节不显示旧的直达发布入口，结案后仍可回看', () => {
  const page = mount();
  expect(screen.queryByRole('link', { name: '核对并确认文档' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '进入发布' })).not.toBeInTheDocument();
  page.show({ ...workflow, currentStep: 'RELEASE' });
  expect(screen.queryByRole('link', { name: '发布与版本' })).not.toBeInTheDocument();
  page.show({
    ...directWorkflow,
    currentStep: 'RELEASE',
    chapters: directWorkflow.chapters?.map((chapter) => ({
      ...chapter,
      confirmedRevisionId: '42',
    })),
  });
  expect(screen.getByRole('button', { name: '核对并发布' })).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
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
    if (path.startsWith(issuePath + '/document?')) return confirmedDocument;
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
  const page = mount({
    ...workflow,
    chapters: [
      {
        documentId: '24',
        chapterIndex: 0,
        title: '装配区能耗口径',
        sectionTitle: '净能耗',
        baselineRevisionId: '41',
        confirmedRevisionId: null,
        bindingId: null,
      },
    ],
  });
  fireEvent.click(screen.getByRole('button', { name: '核对受影响文档' }));
  fireEvent.click(screen.getByRole('button', { name: '处理章节' }));
  expect(await screen.findByText('服务暂时不可用，请稍后重试')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '重新核对' }));
  const impact = within(screen.getByRole('dialog', { name: '修订知识章节' }));
  fireEvent.click(impact.getByRole('button', { name: '手工修订' }));
  fireEvent.change(impact.getByRole('textbox', { name: '修订正文' }), {
    target: { value: '重新核对计量区域与净值。' },
  });
  const checked = impact.getByRole('checkbox', { name: '已核对修订正文与治理依据' });
  await waitFor(() => expect(checked).toBeEnabled());
  fireEvent.click(checked);
  confirm('修订知识章节', '确认章节修订');

  expect(await impact.findByText('计量区域关联需先核对')).toBeInTheDocument();
  expect(impact.getByRole('link', { name: '打开治理条目' })).toHaveAttribute(
    'href',
    '/governance/8?source=2&entry=table&section=relations&candidate=53',
  );
  expect(impact.getByText('装配区能耗口径 · 净能耗')).toBeInTheDocument();
  expect(impact.getByRole('button', { name: '确认章节修订' })).toBeDisabled();
  expect(page.refresh).not.toHaveBeenCalled();
});

/**
 * 确认间隙已有更新时，界面展示新旧引用差异并要求再次人工核对。
 */
it('依据版本冲突后清空确认，以刷新后的版本重新提交', async () => {
  let latest = false;
  let saved = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith(issuePath + '/document?')) {
      if (saved)
        return {
          ...confirmedDocument,
          revisionId: '43',
          document: { ...confirmedDocument.document, version: 9 },
        };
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
          {
            target: { ...fact, kind: 'METRIC', targetId: '56' },
            label: '当前库存',
            previousRevisionId: '2124722676037271554',
            currentRevisionId: '2130509522035224578',
          },
        ],
      };
    }
    throw new Error('未预期的章节请求 ' + path);
  });
  vi.mocked(mutation)
    .mockImplementation(async (path) => {
      if (path.endsWith('/chapter-drafts')) saved = true;
      return { targetId: '24', version: 9 };
    })
    .mockImplementationOnce(async () => {
      // 另一个办理人已保存新文档及治理依据，旧核对不能覆盖。
      latest = true;
      throw new ApiError(409301, '章节治理依据已变化，请重新核对');
    });
  const page = mount(directWorkflow);
  fireEvent.click(screen.getByRole('button', { name: '修订知识章节' }));
  const changes = within(await screen.findByRole('list', { name: '治理依据变更' }));
  expect(changes.getByText('移除引用')).toBeInTheDocument();
  expect(changes.getByText('新增引用')).toBeInTheDocument();
  expect(changes.getByText('依据已更新')).toBeInTheDocument();
  expect(changes.queryByText(/#80|#90|2130509522035224578/)).not.toBeInTheDocument();
  expect(screen.queryByText('查看修订编号')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('checkbox', { name: '只更新治理依据' }));
  fireEvent.click(screen.getByRole('checkbox', { name: '已核对新的治理依据' }));
  confirm('核对章节依据', '确认更新依据');

  expect(await screen.findByText('章节治理依据已变化，请重新核对')).toBeInTheDocument();
  expect(await screen.findByText('新增引用')).toBeInTheDocument();
  const checked = screen.getByRole('checkbox', { name: '已核对新的治理依据' });
  expect(checked).not.toBeChecked();
  expect(screen.getByRole('button', { name: '确认更新依据' })).toBeDisabled();
  fireEvent.click(checked);
  confirm('核对章节依据', '确认更新依据');
  await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    issuePath + '/chapter-drafts',
    'POST',
    {
      scopeVersion: 6,
      documentRevisionId: '42',
      ...chapterAddress,
      basisFingerprint: 'b'.repeat(64),
    },
    'knowledge.edit',
    expect.any(String),
  );
});
