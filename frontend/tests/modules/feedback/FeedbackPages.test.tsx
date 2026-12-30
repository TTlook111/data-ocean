import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { FeedbackIssuePage } from '../../../src/modules/feedback/FeedbackIssuePage';
import { FeedbackQueue } from '../../../src/modules/feedback/FeedbackQueue';
import type {
  FeedbackLifecycle,
  FeedbackTask,
  Issue,
  IssueDetail,
  Resolution,
} from '../../../src/modules/feedback/types';

// 只替换网络，页面继续使用真实路由、表格、页签和表单。
vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/** 列表和详情使用同一个合成事项，保留真实日期、状态和可见性。 */
const occurredAt = '2026-11-22T10:00:00Z';
const issue: Issue = {
  id: '21',
  sourceId: '17',
  sourceName: '库存验收库',
  origin: 'USER_DISLIKE',
  status: 'PENDING_ASSIGNMENT',
  assigneeId: null,
  assigneeName: null,
  updatedAt: occurredAt,
};
const pending: IssueDetail = {
  issue,
  version: 1,
  direction: 'UNDETERMINED',
  canAssign: true,
  canReview: false,
  evidenceRestricted: false,
  question: {
    answerId: 'answer-21',
    question: '常温饮料还有多少库存？',
    supplement: '按上海仓核对',
    executedAt: occurredAt,
    evidence: { title: '可售库存口径', revision: 2, fragment: 3 },
    scope: '按商品型号汇总',
    sql: 'SELECT quantity FROM inventory',
    incomplete: false,
  },
  reports: [{ id: 'report-1', reason: '数量与台账不一致', occurredAt }],
  latestReview: null,
  activities: [],
};

/** 已分派事项保留确认前的原负责人及一次可信操作。 */
const assigned: IssueDetail = {
  ...pending,
  version: 2,
  direction: 'TECHNICAL',
  issue: { ...issue, status: 'IN_PROGRESS', assigneeId: '7', assigneeName: '陈处理员' },
  canReview: true,
  activities: [
    {
      version: 2,
      action: 'ASSIGNED',
      actor: '刘协调人',
      assignee: '陈处理员',
      direction: 'TECHNICAL',
      note: '请复核库存展示',
      rootCause: null,
      occurredAt,
    },
  ],
};

/** #9 型反馈的紧凑用例保留章节及其间接治理依据。 */
const guidedDocument = {
  document: { id: '24', title: '库存口径', version: 2 },
  revisionId: '41',
  content: { title: '库存口径', sections: [{ title: '库存净值', body: '沿用原正文。' }] },
  references: [
    {
      sectionIndex: 0,
      target: { objectId: '7', kind: 'COLUMN', targetId: '39' },
      factRevisionId: '25',
    },
  ],
};
const guidedBasis = {
  documentRevisionId: '41',
  fingerprint: 'a'.repeat(64),
  changes: [
    {
      target: { objectId: '7', kind: 'METRIC', targetId: '90' },
      label: '库存净值指标',
      previousRevisionId: '81',
      currentRevisionId: '91',
    },
  ],
  blocker: null,
};

/**
 * 两个环节共享正式反馈详情形态，接口按实际对象返回数据。
 */
function knowledgeDetail(step: 'GOVERNANCE' | 'DOCUMENT'): IssueDetail {
  return {
    ...assigned,
    knowledgeWorkflow: {
      route: 'GOVERNANCE',
      scopeVersion: 4,
      currentStep: step,
      canWork: true,
      canAssign: true,
      canReview: true,
      fact: { objectId: '7', kind: 'COLUMN', targetId: '39' },
      governanceRevised: step === 'GOVERNANCE',
      documentId: step === 'DOCUMENT' ? '24' : null,
      chapterIndex: step === 'DOCUMENT' ? 0 : null,
      steps: [
        { code: 'GOVERNANCE', handlerId: '7', handlerName: '治理办理人', delegated: false },
        { code: 'DOCUMENT', handlerId: '7', handlerName: '章节办理人', delegated: false },
      ],
      checks: [],
    },
  };
}

/** 文档归因后从本轮已选章节办理，不走另行确认后手动推进的旧入口。 */
const directChapter = { documentId: '24', chapterIndex: 0 };
/**
 * 创建已选定返工章节的知识事项，供页面验证可直接办理的入口。
 */
function directChapterDetail(): IssueDetail {
  const detail = knowledgeDetail('DOCUMENT');
  return {
    ...detail,
    knowledgeWorkflow: {
      ...detail.knowledgeWorkflow!,
      route: 'KNOWLEDGE',
      chapters: [
        {
          ...directChapter,
          title: '库存口径',
          sectionTitle: '库存净值',
          baselineRevisionId: '41',
          confirmedRevisionId: null,
          bindingId: null,
        },
      ],
    },
  };
}
const savedDocument = {
  ...guidedDocument,
  revisionId: '42',
  document: { ...guidedDocument.document, version: 3 },
};

/**
 * 每次页面用例拥有独立缓存和真实历史状态。
 */
function mount(
  path = '/feedback?scope=ALL',
  state?: {
    /** 从详情返回后要恢复焦点的反馈事项。 */
    feedbackFocus?: string;
  },
) {
  const cache = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: Infinity } },
  });
  const url = new URL(path, 'http://feedback.test');
  // 按接口独立回退来源列表，事项列表与详情响应继续由各用例控制。
  if (url.pathname === '/feedback') {
    const response = vi.mocked(api).getMockImplementation();
    vi.mocked(api).mockImplementation(async (path, options) =>
      path === '/feedback/sources' ? [{ id: '17', name: '库存验收库' }] : response?.(path, options),
    );
  }
  const router = createMemoryRouter(
    [
      { path: '/feedback', element: <FeedbackQueue /> },
      { path: '/feedback/:id', element: <FeedbackIssuePage /> },
    ],
    { initialEntries: [{ pathname: url.pathname, search: url.search, state }] },
  );
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return { router, cache };
}

/**
 * 测试列表响应沿用真实分页协议。
 */
function page(items: Issue[], pageNum = 1, total = items.length) {
  return { items, total, pageNum, pageSize: 10 };
}

/**
 * 清除反馈页面各操作的读取与写入历史，独立验证权限和导航。
 */
beforeEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});

/**
 * 已确认的知识事项在正式页面区分反馈责任、阶段办理和补充核查。
 */
it('展示已确认知识主线及独立补充核查', async () => {
  vi.mocked(api).mockResolvedValue({
    ...assigned,
    knowledgeWorkflow: {
      route: 'GOVERNANCE',
      scopeVersion: 4,
      currentStep: 'DOCUMENT',
      canWork: false,
      canAssign: true,
      canReview: true,
      documentId: '24',
      chapterIndex: 0,
      steps: [
        { code: 'GOVERNANCE', handlerId: '4', handlerName: '治理办理人', delegated: false },
        { code: 'DOCUMENT', handlerId: '5', handlerName: '章节办理人', delegated: true },
        { code: 'RELEASE', handlerId: '6', handlerName: '发布办理人', delegated: true },
      ],
      checks: [
        {
          id: 17,
          handlerName: '核查办理人',
          requiredStep: 'RELEASE',
          scope: '核对跨月退货日期',
          state: 'OPEN',
          canSubmit: true,
        },
      ],
    },
  });
  mount('/feedback/21');
  expect(await screen.findByRole('tab', { name: /^办理$/ })).toBeVisible();
  expect(screen.getByRole('button', { name: '转派反馈' })).toBeVisible();
  expect(screen.getByRole('button', { name: '分派环节' })).toBeVisible();
  expect(
    within(screen.getByRole('complementary', { name: '办理进度' })).getByText('章节办理人'),
  ).toBeVisible();
  expect(screen.getByText('核对跨月退货日期')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: /补充核查 · 任务 #/ }));
  expect(screen.getByRole('button', { name: '提交核查结论' })).toBeVisible();
  expect(screen.queryByRole('button', { name: '修订知识章节' })).not.toBeInTheDocument();
});

/**
 * 修正治理在反馈原位确认，随后固定整轮影响清单。
 */
it('原位确认同源治理条目后才进入影响清单', async () => {
  const detail = knowledgeDetail('GOVERNANCE');
  const path = '/governance/sources/17/objects/7/items/COLUMN/39';
  let advanced = false;
  vi.mocked(api).mockImplementation(async (entry) => {
    if (entry === path)
      return {
        version: 8,
        displayName: '库存净值',
        structureBasis: { columnRevisionId: '42' },
        currentRevision: { revision: 1, content: { meaning: '旧口径', unit: '箱' } },
        actions: { canEdit: true, canConfirm: true },
      };
    if (entry === '/feedback/issues/21')
      return {
        ...detail,
        knowledgeWorkflow: {
          ...detail.knowledgeWorkflow!,
          currentStep: advanced ? 'DOCUMENT' : 'GOVERNANCE',
          governanceRevised: false,
          chapters: advanced
            ? [
                {
                  ...directChapter,
                  title: '库存口径',
                  sectionTitle: '库存净值',
                  baselineRevisionId: '41',
                  confirmedRevisionId: null,
                  bindingId: null,
                },
              ]
            : [],
        },
      };
    throw new Error('未预期的读取 ' + entry);
  });
  vi.mocked(mutation).mockImplementation(async (entry) => {
    if (entry.endsWith('/advancements')) advanced = true;
    return { version: 3 };
  });
  const { router } = mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '修改治理条目' }));
  const modal = within(await screen.findByRole('dialog', { name: '修改治理条目' }));
  const save = modal.getByRole('button', { name: '确认治理修订' });
  expect(save).toBeDisabled();
  fireEvent.change(await modal.findByLabelText('修订后的治理定义'), {
    target: { value: '按实际库存变化确认净值' },
  });
  fireEvent.click(save);
  await screen.findByRole('button', { name: '核对受影响文档' });
  expect(router.state.location.pathname).toBe('/feedback/21');
  expect(mutation).toHaveBeenNthCalledWith(
    1,
    path + '/confirmations',
    'POST',
    {
      action: 'CONFIRM',
      precondition: { expectedVersion: 8, expectedStructureRevisionId: '42' },
      draft: { content: { meaning: '按实际库存变化确认净值', unit: '箱' } },
    },
    'governance.confirm',
    expect.any(String),
  );
  expect(mutation).toHaveBeenNthCalledWith(
    2,
    '/feedback/issues/21/knowledge-workflow/advancements',
    'POST',
    { expectedVersion: 2 },
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 工作区逐篇处理前展示实际阻断的指标，复核后原选择可以继续提交。
 */
it('从受影响章节清单打开修订并拦住待复核指标', async () => {
  let awaitingReview = true;
  let advanced = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/feedback/issues/21') {
      if (!advanced) return knowledgeDetail('GOVERNANCE');
      const detail = knowledgeDetail('DOCUMENT');
      return {
        ...detail,
        version: 3,
        knowledgeWorkflow: {
          ...detail.knowledgeWorkflow,
          chapters: [
            {
              documentId: '24',
              chapterIndex: 0,
              title: '库存口径',
              sectionTitle: '库存净值',
              baselineRevisionId: '41',
              confirmedRevisionId: null,
              bindingId: null,
            },
          ],
        },
      };
    }
    if (path.includes('/document?')) return guidedDocument;
    if (path.includes('/chapter-basis?')) {
      return awaitingReview
        ? {
            ...guidedBasis,
            fingerprint: null,
            changes: [],
            blocker: {
              target: guidedBasis.changes[0].target,
              label: '库存净值指标',
              reason: '指标的审核依据需要复核',
            },
          }
        : guidedBasis;
    }
    throw new Error('未预期的读取 ' + path);
  });
  vi.mocked(mutation).mockImplementation(async (path) => {
    if (path.endsWith('/advancements')) advanced = true;
    return { version: 3 };
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '核对受影响文档' }));
  const workspace = await screen.findByRole('region', { name: '核对受影响的知识文档' });
  fireEvent.click(within(workspace).getByRole('button', { name: '处理章节' }));
  const dialog = await screen.findByRole('dialog', { name: '修订知识章节' });
  expect(await within(dialog).findByText('库存净值指标需先核对')).toBeInTheDocument();
  expect(within(dialog).getByText('生成建议或手工修订')).toBeInTheDocument();
  fireEvent.click(within(dialog).getByRole('button', { name: '手工修订' }));
  expect(within(dialog).getByRole('button', { name: '确认章节修订' })).toBeDisabled();
  expect(mutation).toHaveBeenCalledOnce();

  awaitingReview = false;
  fireEvent.click(within(dialog).getByRole('button', { name: '重新核对' }));
  await waitFor(() =>
    expect(
      within(dialog).getByRole('checkbox', { name: '已核对修订正文与治理依据' }),
    ).toBeEnabled(),
  );
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/21/knowledge-workflow/advancements',
    'POST',
    { expectedVersion: 2 },
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 事项 #9 型返工只打开指定章节，原批次的其他成员保留原生效版本。
 */
it('在影响清单定位复验退回的章节并保留已发布文档', async () => {
  const detail = knowledgeDetail('DOCUMENT');
  const chapter = {
    documentId: '24',
    chapterIndex: 0,
    title: '库存口径',
    sectionTitle: '库存净值',
    baselineRevisionId: '41',
    confirmedRevisionId: null,
    bindingId: null,
  };
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/feedback/issues/21')
      return {
        ...detail,
        knowledgeWorkflow: {
          ...detail.knowledgeWorkflow,
          chapters: [
            chapter,
            {
              ...chapter,
              documentId: '25',
              title: '月末盘点',
              confirmedRevisionId: '52',
              bindingId: '55',
            },
          ],
        },
        resolution: {
          verification: { decision: 'FAILED', valid: false, actual: '库存净值章节漏掉退货条件' },
        },
      };
    if (path.endsWith('/document?documentId=24&chapterIndex=0')) return guidedDocument;
    if (path.includes('/chapter-basis?')) return guidedBasis;
    throw new Error('未预期的返工读取 ' + path);
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '核对受影响文档' }));
  const workspace = within(screen.getByRole('region', { name: '核对受影响的知识文档' }));
  expect(workspace.getByText('1 篇待核对')).toBeVisible();
  expect(workspace.getByText(/库存净值章节漏掉退货条件/)).toBeVisible();
  const retained = within(workspace.getByRole('row', { name: /月末盘点/ }));
  expect(retained.getByText('已发布')).toBeVisible();
  expect(retained.getByRole('link', { name: '查看章节' })).toHaveAttribute(
    'href',
    '/knowledge/25?source=17&revisionId=52',
  );
  expect(workspace.queryByRole('button', { name: '核对并发布' })).not.toBeInTheDocument();
  fireEvent.click(workspace.getByRole('button', { name: '核对依据' }));
  const dialog = within(await screen.findByRole('dialog', { name: '核对章节依据' }));
  expect(await dialog.findByText('库存口径 · 库存净值')).toBeInTheDocument();
  expect(dialog.queryByRole('textbox', { name: '修订正文' })).not.toBeInTheDocument();
  fireEvent.click(dialog.getByRole('button', { name: /取\s*消|cancel/i }));
  expect(workspace.getByText('1 篇待核对')).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 核查工作区从原问证据发起，可继续按已经生效的修复版本办理。
 */
it('在独立核查页选择已有生效版本覆盖原问题', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    expect(path).toBe('/feedback/issues/21');
    return { ...assigned, direction: 'UNDETERMINED' };
  });
  vi.mocked(mutation).mockResolvedValue({ version: 3 });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '核查并确认归因' }));
  const workspace = within(screen.getByRole('region', { name: '核查并确认归因' }));
  expect(workspace.getByText('常温饮料还有多少库存？')).toBeInTheDocument();
  expect(workspace.getByText('可售库存口径 · r2')).toBeInTheDocument();
  expect(workspace.getByRole('button', { name: '确认归因' })).toBeDisabled();
  fireEvent.click(workspace.getByRole('button', { name: '已有生效版本覆盖原问题' }));
  await waitFor(() => expect(workspace.getByRole('button', { name: '确认归因' })).toBeEnabled());
  fireEvent.change(await workspace.findByLabelText('核查结论与依据'), {
    target: { value: '对账已发布知识覆盖问题范围' },
  });
  fireEvent.click(workspace.getByRole('button', { name: '确认归因' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/feedback/issues/21/knowledge-workflow/reviews',
      'POST',
      expect.objectContaining({
        route: 'EXISTING',
        review: { expectedVersion: 2, basis: '对账已发布知识覆盖问题范围' },
      }),
      'feedback.process',
      expect.any(String),
    ),
  );
});

/**
 * 未定位可保存核查线索，工作区中可以返回原事项再继续办理。
 */
it('保存尚未定位的线索前可以返回事项重新核查', async () => {
  vi.mocked(api).mockResolvedValue(assigned);
  vi.mocked(mutation).mockResolvedValue({ version: 3 });
  mount('/feedback/21');
  const open = await screen.findByRole('button', { name: '核查并确认归因' });
  fireEvent.click(open);
  let workspace = within(screen.getByRole('region', { name: '核查并确认归因' }));
  fireEvent.click(workspace.getByRole('button', { name: '返回事项 #21' }));
  expect(screen.queryByRole('region', { name: '核查并确认归因' })).not.toBeInTheDocument();
  fireEvent.click(open);
  workspace = within(screen.getByRole('region', { name: '核查并确认归因' }));
  fireEvent.click(workspace.getByRole('button', { name: '尚未定位' }));
  fireEvent.change(await workspace.findByLabelText('已发现的线索'), {
    target: { value: '来源范围已确认，具体治理对象仍待定位' },
  });
  fireEvent.click(workspace.getByRole('button', { name: '保存线索' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/feedback/issues/21/knowledge-workflow/reviews',
      'POST',
      expect.objectContaining({ route: 'UNLOCATED' }),
      'feedback.process',
      expect.any(String),
    ),
  );
});

/**
 * 核查人按原依据定位同源候选，确认具体字段和实际修订。
 */
it('独立核查页检索治理候选并固定选中版本', async () => {
  const target = { objectId: '7', kind: 'COLUMN', targetId: '39' };
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/feedback/issues/21') {
      // 核查工作区展示原点踩关联的文字答复及有限结果。
      return {
        ...assigned,
        question: {
          ...assigned.question,
          answerText: '原回答将退货计入了入库月份。',
          answerData: {
            columns: [{ name: 'qty', label: '库存数量' }],
            rows: [['36']],
            truncated: true,
          },
        },
      };
    }
    if (path.endsWith('/governance-candidates')) {
      return [
        {
          target: { ...target, targetId: '40' },
          revisionId: '75',
          label: '销售单位',
          basis: 'EXECUTED',
        },
      ];
    }
    if (path.includes('/facts?keyword=')) {
      // 同源检索可以找到相关列表以外的条目，并提交该条目的实际确认修订。
      return { items: [{ fact: { target, revisionId: '74', label: '负库存计量字段' } }], total: 1 };
    }
    throw new Error('未预期的候选请求 ' + path);
  });
  vi.mocked(mutation).mockResolvedValue({ version: 3 });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '核查并确认归因' }));
  const workspace = within(screen.getByRole('region', { name: '核查并确认归因' }));
  expect(workspace.getByText('原回答将退货计入了入库月份。')).toBeVisible();
  expect(workspace.getByText('36', { selector: 'td' })).toBeVisible();
  expect(workspace.getByText('显示原结果的部分数据')).toBeVisible();
  fireEvent.click(workspace.getByRole('button', { name: '治理定义缺失或有误' }));
  expect(await workspace.findByRole('radio', { name: /销售单位/ })).not.toBeChecked();
  expect(workspace.getByText(/实际执行使用/)).toBeVisible();
  fireEvent.click(workspace.getByRole('button', { name: '搜索同源条目' }));
  expect(api).not.toHaveBeenCalledWith(expect.stringContaining('/facts?page'));
  fireEvent.change(workspace.getByLabelText('搜索同源治理条目'), { target: { value: '负库存' } });
  fireEvent.click(await workspace.findByRole('radio', { name: /负库存计量字段/ }));
  expect(workspace.queryByRole('radio', { name: /销售单位/ })).not.toBeInTheDocument();
  fireEvent.click(workspace.getByRole('button', { name: '返回相关条目' }));
  expect(workspace.getByRole('radio', { name: /负库存计量字段/ })).toBeChecked();
  expect(api).toHaveBeenCalledWith(
    expect.stringMatching(/facts\?keyword=.+&pageNum=1&pageSize=10/),
  );
  fireEvent.change(await workspace.findByLabelText('核查结论与依据'), {
    target: { value: '数据源和编号核对一致' },
  });
  fireEvent.click(workspace.getByRole('button', { name: '确认归因和对象' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/feedback/issues/21/knowledge-workflow/reviews',
      'POST',
      expect.objectContaining({ route: 'GOVERNANCE', fact: target, factRevisionId: '74' }),
      'feedback.process',
      expect.any(String),
    ),
  );
});

/**
 * 确认受影响章节时使用保存回执的确切聚合版本，避免误确认他人的新草稿。
 */
it.each([false, true])('逐章保存后的确切修订核对（并发改稿 $0）', async (concurrent) => {
  let saved = false;
  const original = knowledgeDetail('DOCUMENT');
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/feedback/issues/21') {
      return {
        ...original,
        knowledgeWorkflow: {
          ...original.knowledgeWorkflow,
          chapters: [
            {
              documentId: '24',
              chapterIndex: 0,
              title: '库存口径',
              sectionTitle: '库存净值',
              baselineRevisionId: '41',
              confirmedRevisionId: null,
              bindingId: null,
            },
          ],
        },
      };
    }
    if (path.includes('/document?')) {
      return saved
        ? {
            ...guidedDocument,
            revisionId: '42',
            document: { ...guidedDocument.document, version: concurrent ? 4 : 3 },
          }
        : guidedDocument;
    }
    if (path.includes('/chapter-basis?')) return guidedBasis;
    throw new Error('未预期的读取 ' + path);
  });
  vi.mocked(mutation).mockImplementation(async (path) => {
    if (path.endsWith('/chapter-drafts')) saved = true;
    return { targetId: '24', version: 3 };
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '核对受影响文档' }));
  const workspace = await screen.findByRole('region', { name: '核对受影响的知识文档' });
  fireEvent.click(within(workspace).getByRole('button', { name: '处理章节' }));
  const dialog = await screen.findByRole('dialog', { name: '修订知识章节' });
  fireEvent.click(await within(dialog).findByRole('button', { name: '手工修订' }));
  const editor = await within(dialog).findByRole('textbox', { name: '修订正文' });
  const checked = within(dialog).getByRole('checkbox', { name: '已核对修订正文与治理依据' });
  await waitFor(() => expect(checked).toBeEnabled());
  fireEvent.change(editor, { target: { value: '在当前业务日按调整后的口径核对。' } });
  fireEvent.click(checked);
  fireEvent.click(within(dialog).getByRole('button', { name: '确认章节修订' }));
  if (concurrent) {
    expect(
      await within(dialog).findByText('文档已产生其他修订，请重新核对本章后确认'),
    ).toBeInTheDocument();
    expect(mutation).toHaveBeenCalledOnce();
  } else {
    await waitFor(() =>
      expect(mutation).toHaveBeenLastCalledWith(
        '/feedback/issues/21/knowledge-workflow/chapter-confirmations',
        'POST',
        { expectedVersion: 2, documentId: '24', chapterIndex: 0, revisionId: '42' },
        'feedback.process',
        expect.any(String),
      ),
    );
  }
});

/**
 * 只更新依据需要显式核对，发送实际确认的指纹而不覆盖原正文。
 */
it('仅保存已核对的新治理依据并保留原正文', async () => {
  let saved = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/feedback/issues/21') return directChapterDetail();
    if (path.includes('/knowledge-workflow/document?'))
      return saved ? savedDocument : guidedDocument;
    if (path.includes('/chapter-basis?')) return guidedBasis;
    throw new Error('未预期的读取 ' + path);
  });
  vi.mocked(mutation)
    .mockRejectedValueOnce(new Error('暂时无法核实提交结果'))
    .mockImplementation(async (path) => {
      if (path.endsWith('/chapter-drafts')) saved = true;
      return { targetId: '24', version: 3 };
    });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '修订知识章节' }));
  const dialog = screen.getByRole('dialog', { name: '修订知识章节' });
  const changes = within(await within(dialog).findByRole('list', { name: '治理依据变更' }));
  expect(changes.getByText('库存净值指标')).toBeInTheDocument();
  expect(changes.getByText('依据已更新')).toBeInTheDocument();
  expect(within(dialog).getByRole('button', { name: '手工修订' })).toBeEnabled();
  fireEvent.click(within(dialog).getByRole('checkbox', { name: '只更新治理依据' }));
  expect(within(dialog).queryByRole('textbox', { name: '修订正文' })).not.toBeInTheDocument();
  await waitFor(() => expect(within(dialog).getByText('沿用原正文。')).toBeVisible());
  expect(within(dialog).getByRole('button', { name: '确认更新依据' })).toBeDisabled();
  fireEvent.click(within(dialog).getByRole('checkbox', { name: '已核对新的治理依据' }));
  fireEvent.click(within(dialog).getByRole('button', { name: '确认更新依据' }));

  // 结果未知时保留已确认依据，仍以原命令重试。
  expect(await within(dialog).findByText('暂时无法核实提交结果')).toBeInTheDocument();
  expect(within(dialog).getByRole('checkbox', { name: '已核对新的治理依据' })).toBeChecked();
  fireEvent.click(within(dialog).getByRole('button', { name: '确认更新依据' }));
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(3));
  expect(mutation).toHaveBeenNthCalledWith(
    2,
    '/feedback/issues/21/knowledge-workflow/chapter-drafts',
    'POST',
    {
      scopeVersion: 4,
      documentRevisionId: '41',
      ...directChapter,
      basisFingerprint: guidedBasis.fingerprint,
    },
    'knowledge.edit',
    expect.any(String),
  );
  expect(vi.mocked(mutation).mock.calls[1]).toEqual(vi.mocked(mutation).mock.calls[0]);
});

/**
 * 沿用正文修订时需要实际修改，手工提交保留正文模式的接口。
 */
it('保留正常正文修订入口和实际改动校验', async () => {
  let saved = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/feedback/issues/21') return directChapterDetail();
    if (path.includes('/knowledge-workflow/document?'))
      return saved ? savedDocument : guidedDocument;
    if (path.includes('/chapter-basis?')) return { ...guidedBasis, changes: [] };
    throw new Error('未预期的读取 ' + path);
  });
  vi.mocked(mutation).mockImplementation(async (path) => {
    if (path.endsWith('/chapter-drafts')) saved = true;
    return { targetId: '24', version: 3 };
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '修订知识章节' }));
  const dialog = screen.getByRole('dialog', { name: '修订知识章节' });
  fireEvent.click(await within(dialog).findByRole('button', { name: '手工修订' }));
  const editor = await within(dialog).findByRole('textbox', { name: '修订正文' });
  const checked = within(dialog).getByRole('checkbox', { name: '已核对修订正文与治理依据' });
  const save = within(dialog).getByRole('button', { name: '确认章节修订' });
  expect(
    within(dialog).queryByRole('checkbox', { name: '只更新治理依据' }),
  ).not.toBeInTheDocument();
  await waitFor(() => expect(checked).toBeEnabled());
  fireEvent.click(checked);
  expect(save).toBeDisabled();
  fireEvent.change(editor, { target: { value: '核对后的库存正文。' } });
  expect(checked).not.toBeChecked();
  fireEvent.click(checked);
  fireEvent.click(save);
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/feedback/issues/21/knowledge-workflow/chapter-drafts',
      'POST',
      { scopeVersion: 4, documentRevisionId: '41', ...directChapter, body: '核对后的库存正文。' },
      'knowledge.edit',
      expect.any(String),
    ),
  );
});

/**
 * 标题直达证据，不带入待办动作。返回时焦点应回到实际使用的入口。
 */
it('待分派事项可单独查看原问题与证据，保留队列条件和标题焦点', async () => {
  const summary = '常温饮料还有多少库存？';
  const queue = '?scope=MINE&sourceId=17&pageNum=2&pageSize=10';
  vi.mocked(api).mockImplementation(async (path) => {
    // 同行保留可执行的分派入口，区分读证据和去办理。
    if (path === '/feedback/issues/21') return pending;
    return page([{ ...issue, summary, nextAction: '分派负责人' }], 2, 11);
  });
  const { router } = mount('/feedback' + queue);
  const link = await screen.findByRole('link', { name: /常温饮料.*#21/ });
  expect(link).toHaveAttribute('href', '/feedback/21' + queue + '&tab=evidence');
  expect(screen.getByRole('button', { name: '分派负责人，事项 #21' })).toBeVisible();
  fireEvent.click(link);
  expect(await screen.findByRole('tab', { name: '原问题与证据', selected: true })).toBeVisible();
  expect(screen.getByText('数量与台账不一致')).toBeVisible();
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(mutation).not.toHaveBeenCalled();

  // 切换页签后仍回到标题，不误聚焦下一步。
  fireEvent.click(screen.getByRole('tab', { name: '记录与回告' }));
  fireEvent.click(screen.getByRole('button', { name: '返回队列' }));
  expect(router.state.location.search).toBe(queue);
  await waitFor(() => expect(screen.getByRole('link', { name: /常温饮料.*#21/ })).toHaveFocus());
});

/**
 * 分组、查询和换页均交给服务端，查看后返回原筛选、页码和焦点。
 */
it('在队列筛选、分页并通过同一编号返回', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/feedback/issues/21') return pending;
    const params = new URLSearchParams(path.split('?')[1]);
    return page([issue], Number(params.get('pageNum') ?? 1), 22);
  });
  const { router } = mount();
  await screen.findByRole('button', { name: '办理，事项 #21' });
  // 先选择范围，随后才读到筛选和表格，三者共用同一队列面板。
  const queue = screen.getByRole('region', { name: '问题队列与处理' });
  const scope = within(queue).getByRole('tab', { name: '全部事项', selected: true });
  const criteria = within(queue).getByRole('region', { name: '查询问题事项' });
  const [table] = within(queue).getAllByRole('table');
  expect(scope.compareDocumentPosition(criteria)).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
  expect(criteria.compareDocumentPosition(table)).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
  expect(screen.getByText('问数点踩')).toBeVisible();
  expect(screen.getAllByText('待分派')).toHaveLength(2);
  fireEvent.click(screen.getByRole('tab', { name: '待我处理' }));
  await waitFor(() => expect(router.state.location.search).toContain('scope=MINE'));
  fireEvent.mouseDown(screen.getByRole('combobox', { name: '数据源' }));
  fireEvent.click(
    await screen.findByText('库存验收库', { selector: '.ant-select-item-option-content' }),
  );
  fireEvent.click(screen.getByRole('button', { name: /查\s*询/ }));
  await waitFor(() =>
    expect(vi.mocked(api)).toHaveBeenCalledWith('/feedback/issues?sourceId=17&scope=MINE'),
  );
  fireEvent.click(await screen.findByTitle('2'));
  await waitFor(() =>
    expect(vi.mocked(api)).toHaveBeenCalledWith(
      '/feedback/issues?sourceId=17&scope=MINE&pageNum=2&pageSize=10',
    ),
  );
  fireEvent.click(await screen.findByRole('button', { name: '办理，事项 #21' }));
  expect(await screen.findByRole('heading', { name: '事项 #21' })).toHaveFocus();
  // 带查询条件进入详情后切页签，返回只还原队列参数。
  const queueSearch = router.state.location.search;
  fireEvent.click(screen.getByRole('tab', { name: '原问题与证据' }));
  expect(router.state.location.search).toBe(queueSearch + '&tab=evidence');
  fireEvent.click(screen.getByRole('button', { name: '返回队列' }));
  expect(router.state.location.search).toBe(queueSearch);
  expect(router.state.location.search).toContain('pageNum=2');
  await waitFor(() => expect(screen.getByRole('button', { name: '办理，事项 #21' })).toHaveFocus());
  expect(
    screen
      .getByRole('region', { name: '问题队列与处理' })
      .querySelector('.feedback-return-highlight'),
  ).not.toBeInTheDocument();
});

/**
 * 确认结案后按当前筛选的真实结果决定反馈，返回不改变原页码。
 */
it.each([
  ['仍在第二页', 'ALL', 'same-page'],
  ['移出我负责的', 'OWNED', 'removed'],
  ['仍匹配筛选但移到另一页', 'ALL', 'different-page'],
] as const)('结案返回队列时事项%s', async (_, scope, placement) => {
  let detail: IssueDetail = {
    ...assigned,
    issue: { ...assigned.issue, status: 'PENDING_VERIFICATION' },
    knowledgeWorkflow: { ...knowledgeDetail('DOCUMENT').knowledgeWorkflow!, currentStep: 'CLOSE' },
    resolution: {
      canSubmitResult: false,
      canVerify: false,
      canResolve: true,
      canCloseOther: false,
      result: null,
      verification: null,
      notice: null,
    },
  };
  const keyword = encodeURIComponent('库存');
  const search = `?keyword=${keyword}&sourceId=17&scope=${scope}&pageNum=2&pageSize=10`;
  const membership = `/feedback/issues?issueId=21&keyword=${keyword}&sourceId=17&scope=${scope}`;
  vi.mocked(api).mockImplementation(async (path) => {
    // 详情、结案预览、列表与定向核对分别返回各自实际能读取的结果。
    if (path === '/feedback/issues/21') return detail;
    if (path.startsWith('/feedback/issues/21/closure-preview?')) {
      return {
        version: detail.version,
        recipientId: '5',
        recipientName: '提问人',
        template: 'RESOLVED',
      };
    }
    if (path === membership) return page(placement === 'removed' ? [] : [detail.issue]);
    const stillHere = detail.issue.status !== 'RESOLVED' || placement === 'same-page';
    return page(stillHere ? [detail.issue] : [{ ...assigned.issue, id: '22' }], 2, 13);
  });
  vi.mocked(mutation).mockImplementation(async <T,>() => {
    // 只有确认写入后，服务端才将该事项切换为结案状态。
    detail = {
      ...detail,
      version: 3,
      issue: { ...detail.issue, status: 'RESOLVED' },
      knowledgeWorkflow: { ...detail.knowledgeWorkflow!, currentStep: 'DONE' },
    };
    return { targetId: '21', version: 3 } as T;
  });
  const { router } = mount('/feedback' + search);
  fireEvent.click(await screen.findByRole('button', { name: '办理，事项 #21' }));
  fireEvent.click(await screen.findByRole('button', { name: '结案并回告' }));
  fireEvent.change(screen.getByLabelText('结案结论'), { target: { value: '库存已复验' } });
  fireEvent.change(screen.getByLabelText('结案依据'), { target: { value: '库存台账' } });
  fireEvent.click(screen.getByRole('button', { name: '核对结案与回告' }));
  fireEvent.click(await screen.findByRole('button', { name: '结案并确认回告' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  // 结案后通过办理区进入记录，再回队列仍能收到本次办理的结果提示。
  fireEvent.click(await screen.findByRole('button', { name: '查看处理结果' }));
  expect(router.state.location.search).toBe(search + '&tab=history');
  fireEvent.click(screen.getByRole('button', { name: '返回队列' }));
  expect(router.state.location.search).toBe(search);

  if (placement === 'same-page') {
    // 保留事项入口焦点，强调真实回读的已解决标签。
    const trigger = await screen.findByRole('button', { name: '查看结果，事项 #21' });
    await waitFor(() => expect(trigger).toHaveFocus());
    expect(trigger.closest('tr')?.querySelector('.feedback-return-highlight')).toHaveTextContent(
      '已解决',
    );
    expect(api).not.toHaveBeenCalledWith(membership, expect.anything());
    return;
  }
  await waitFor(() => expect(screen.getByLabelText('问题摘要或编号')).toHaveFocus());
  await waitFor(() => expect(api).toHaveBeenCalledWith(membership, expect.anything()));
  if (placement === 'removed') {
    // 排除该事项后给出实际结案去向，保留原分组。
    expect(await screen.findByText('事项 #21 已解决，可在「结案回看」查看')).toBeVisible();
    expect(screen.getByRole('tab', { name: '我负责的', selected: true })).toBeVisible();
  } else {
    // 同样不在当前页的事项若仍符合条件，不能误报为移出分组。
    expect(screen.queryByText(/事项 #21 已解决，可在/)).not.toBeInTheDocument();
  }
});

/**
 * 待办入口直接显示当前动作，保留事项编号、关联任务与回程焦点。
 */
it('待我处理按具体下一步进入事项并返回原行', async () => {
  const todo = {
    ...issue,
    nextAction: '用原问题复验',
    todoTask: 'main',
    createdAt: '2026-11-21T11:00:00Z',
  };
  vi.mocked(api).mockImplementation(async (path) => {
    // 进入详情仍读取当前权限，队列仅携带待办定位。
    if (path === '/feedback/issues/21') return pending;
    return page([todo, { ...issue, id: '22', nextAction: '分派负责人' }]);
  });
  const { router } = mount('/feedback?scope=MINE');
  const action = await screen.findByRole('button', { name: '用原问题复验，事项 #21' });
  const row = within(action.closest('tr')!);
  expect(row.getByText('库存验收库').closest('td')).toHaveTextContent('问数点踩');
  expect(row.getByText('更新 2026-11-22 18:00').closest('td')).toHaveTextContent(
    '提出 2026-11-21 19:00',
  );
  expect(row.getAllByText('用原问题复验')).toHaveLength(1);
  expect(screen.getByRole('button', { name: '分派负责人，事项 #22' })).toBeVisible();
  fireEvent.click(action);
  expect(await screen.findByRole('heading', { name: '事项 #21' })).toBeVisible();
  fireEvent.click(screen.getByRole('tab', { name: '记录与回告' }));
  expect(router.state.location.state).toMatchObject({
    feedbackFromTodo: true,
    feedbackTodoTask: 'main',
  });
  fireEvent.click(screen.getByRole('button', { name: '返回队列' }));
  await waitFor(() =>
    expect(screen.getByRole('button', { name: '用原问题复验，事项 #21' })).toHaveFocus(),
  );
});

/**
 * 非本人待办只提示进度，等待、已结案和合并状态均保留实际可用的回看入口。
 */
it('在固定入口旁区分下一步提示和回看动作', async () => {
  vi.mocked(api).mockResolvedValue(
    page([
      { ...issue, nextAction: '分派负责人' },
      { ...issue, id: '22', status: 'PENDING_SUPPLEMENT', nextAction: '等待用户补充' },
      { ...issue, id: '23', status: 'RESOLVED', nextAction: '查看结果' },
      { ...issue, id: '24', status: 'MERGED', nextAction: '查看主事项' },
      { ...issue, id: '25', status: 'IN_PROGRESS', nextAction: '等待修复生效' },
    ]),
  );
  mount();
  const action = await screen.findByRole('button', { name: '查看详情，事项 #21' });
  expect(action.closest('td')).toHaveTextContent('分派负责人');
  expect(screen.queryByRole('button', { name: /分派负责人/ })).toBeNull();
  const waiting = screen.getByRole('button', { name: '查看进度，事项 #22' });
  expect(waiting.closest('td')).toHaveTextContent('等待用户补充');
  expect(waiting.closest('tr')).toHaveTextContent('提出 —');
  expect(
    screen.getByRole('button', { name: '查看结果，事项 #23' }).closest('td'),
  ).toHaveTextContent(/^查看结果$/);
  expect(
    screen.getByRole('button', { name: '查看合并，事项 #24' }).closest('td'),
  ).toHaveTextContent('查看主事项');
  expect(
    screen.getByRole('button', { name: '查看进度，事项 #25' }).closest('td'),
  ).toHaveTextContent('等待修复生效');
});

/**
 * 返回时事项已移出筛选范围则回查询输入，已用条件可以整体清空。
 */
it('在无匹配或无权限时提供不同的反馈', async () => {
  vi.mocked(api).mockResolvedValue(page([]));
  const { router, cache } = mount('/feedback?issueId=21&scope=MINE', { feedbackFocus: '21' });
  expect(await screen.findByText('没有匹配的记录')).toBeVisible();
  const number = screen.getByLabelText('问题摘要或编号');
  expect(number).toHaveFocus();
  fireEvent.click(screen.getByRole('button', { name: '清空条件' }));
  expect(await screen.findByText('暂无待办事项')).toBeVisible();
  expect(router.state.location.search).toBe('?scope=MINE');
  vi.mocked(api).mockRejectedValue(new ApiError(403003, '禁止读取'));
  await act(() => cache.invalidateQueries({ queryKey: ['feedback-issues'] }));
  expect(await screen.findByText('当前无权查看这些记录')).toBeVisible();
  expect(screen.queryByRole('table')).not.toBeInTheDocument();
});

/**
 * 读失败的重试只重读同一过滤条件，负责人和新状态均可辨认。
 */
it('重读失败列表并保留我负责的分组', async () => {
  let fail = true;
  vi.mocked(api).mockImplementation(async () => {
    if (fail) {
      fail = false;
      throw new Error('连接中断');
    }
    return page([
      {
        ...issue,
        origin: 'TECHNICAL_FAILURE',
        status: 'IN_PROGRESS',
        assigneeId: '7',
        assigneeName: '陈处理员',
      },
    ]);
  });
  mount('/feedback?scope=OWNED');
  fireEvent.click(await screen.findByRole('button', { name: '重新加载' }));
  expect(await screen.findByText('陈处理员')).toBeVisible();
  expect(screen.getByText('处理中')).toBeVisible();
  expect(
    vi
      .mocked(api)
      .mock.calls.map(([path]) => path)
      .filter((path) => path.startsWith('/feedback/issues')),
  ).toEqual(['/feedback/issues?scope=OWNED', '/feedback/issues?scope=OWNED']);
});

/**
 * 直接打开分享链接与刷新共用初始地址，未知或重复的页签不能误选。
 */
it.each([
  ['?tab=evidence', '原问题与证据'],
  ['?tab=history', '记录与回告'],
  ['?tab=unknown', '办理'],
  ['?tab=history&tab=evidence', '办理'],
])('反馈详情直达 %s 时选中%s', async (search, name) => {
  vi.mocked(api).mockResolvedValue(pending);
  mount('/feedback/21' + search);
  expect(await screen.findByRole('tab', { name, selected: true })).toBeVisible();
  expect(api).toHaveBeenCalledWith('/feedback/issues/21');
});

/**
 * 浏览器前进后退只恢复当前页签，回到默认页签后地址不带详情参数。
 */
it('反馈详情页签随浏览器历史恢复，切换不重新请求或办理', async () => {
  vi.mocked(api).mockResolvedValue(pending);
  const { router } = mount('/feedback/21');
  await screen.findByRole('tab', { name: '办理', selected: true });
  fireEvent.click(screen.getByRole('tab', { name: '原问题与证据' }));
  expect(router.state.location.search).toBe('?tab=evidence');
  fireEvent.click(screen.getByRole('tab', { name: '记录与回告' }));
  expect(router.state.location.search).toBe('?tab=history');
  await act(async () => router.navigate(-1));
  expect(screen.getByRole('tab', { name: '原问题与证据', selected: true })).toBeVisible();
  await act(async () => router.navigate(1));
  expect(screen.getByRole('tab', { name: '记录与回告', selected: true })).toBeVisible();
  fireEvent.click(screen.getByRole('tab', { name: '办理' }));
  expect(router.state.location.search).toBe('');
  expect(vi.mocked(api).mock.calls.filter(([path]) => path === '/feedback/issues/21')).toHaveLength(
    1,
  );
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 直接打开证据也必须遵守本次读取返回的权限范围。
 */
it('证据页签直达时不展示受限的原问', async () => {
  vi.mocked(api).mockResolvedValue({ ...pending, evidenceRestricted: true, question: null });
  mount('/feedback/21?tab=evidence');
  expect(await screen.findByText('当前无权查看原问题与业务证据')).toBeVisible();
  expect(screen.queryByText('按上海仓核对')).toBeNull();
});

/**
 * 原问、用户补充、反馈和 SQL 在相应区域独立呈现。
 */
it('核对完整证据与尚无处理记录', async () => {
  vi.mocked(api).mockResolvedValue(pending);
  mount('/feedback/21');
  await screen.findByRole('heading', { name: '事项 #21' });
  fireEvent.click(screen.getByRole('tab', { name: '原问题与证据' }));
  expect(
    within(screen.getByRole('region', { name: '原问题' })).getByText('按上海仓核对'),
  ).toBeVisible();
  expect(
    within(screen.getByRole('region', { name: '点踩原因' })).getByText('数量与台账不一致'),
  ).toBeVisible();
  const basis = within(screen.getByRole('complementary', { name: '当次查询依据' }));
  expect(basis.getByText('可售库存口径 · r2 · 片段 4')).toBeVisible();
  expect(basis.getByText('answer-21')).toBeVisible();
  expect(basis.getByText('查看 SQL').closest('details')).not.toHaveAttribute('open');
  fireEvent.click(screen.getByRole('tab', { name: '记录与回告' }));
  expect(screen.getByText('暂无处理记录')).toBeVisible();
});

/**
 * 旧历史只有能从当次事实核对的字段，缺失不会虚构为正常证据。
 */
it('显示不完整证据、到期原因及受限的原问题', async () => {
  vi.mocked(api).mockResolvedValue({
    ...pending,
    question: {
      ...pending.question,
      question: null,
      supplement: null,
      evidence: null,
      executedAt: null,
      scope: null,
      sql: null,
      incomplete: true,
    },
    reports: [{ id: 'old', reason: null, occurredAt }],
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('tab', { name: '原问题与证据' }));
  expect(screen.getByText('证据不完整')).toBeVisible();
  expect(screen.getByText('原问题受限')).toBeVisible();
  expect(screen.getByText('原文受限或已到期')).toBeVisible();
  expect(screen.queryByText('查看 SQL')).not.toBeInTheDocument();
});

/**
 * 自动事项没有可见诊断时仍能回看原问编号，不显示空诊断段。
 */
it('诊断为空时保留原问证据及查询编号', async () => {
  vi.mocked(api).mockResolvedValue({
    ...assigned,
    issue: { ...assigned.issue, origin: 'QUERY_KNOWLEDGE_GAP' },
    question: { ...pending.question, evidence: null, incomplete: true },
    incidents: [],
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('tab', { name: '原问题与证据' }));
  expect(screen.queryByRole('region', { name: '问数诊断' })).not.toBeInTheDocument();
  const basis = within(screen.getByRole('complementary', { name: '当次查询依据' }));
  expect(basis.getByText('原问数编号')).toBeVisible();
  expect(basis.getByText('answer-21')).toBeVisible();
});

/**
 * 重新核权后撤下正在阅读的原文，保留负责人可执行的核查。
 */
it('证据撤权后清理旧正文并保留处理入口', async () => {
  vi.mocked(api).mockResolvedValue(pending);
  const { cache } = mount('/feedback/21');
  fireEvent.click(await screen.findByRole('tab', { name: '原问题与证据' }));
  expect(screen.getByText('常温饮料还有多少库存？')).toBeVisible();
  const review = {
    version: 2,
    action: 'REVIEWED',
    actor: '陈处理员',
    assignee: null,
    note: null,
    rootCause: null,
    direction: null,
    occurredAt,
  };
  vi.mocked(api).mockResolvedValue({
    ...pending,
    version: 2,
    canAssign: false,
    canReview: true,
    issue: { ...issue, status: 'IN_PROGRESS', assigneeId: '7', assigneeName: '陈处理员' },
    latestReview: review,
    activities: [review],
    evidenceRestricted: true,
    question: null,
    reports: [],
  });
  await act(() => cache.invalidateQueries({ queryKey: ['feedback-issue'] }));
  expect(await screen.findByText('当前无权查看原问题与业务证据')).toBeVisible();
  expect(screen.queryByText('常温饮料还有多少库存？')).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '记录核查' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '核查并确认归因' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '重新分派' })).not.toBeInTheDocument();
});

/**
 * 可恢复错误不把旧详情伪装成正常结果。
 */
it('详情加载失败后重试同一事项', async () => {
  vi.mocked(api).mockRejectedValueOnce(new Error('连接中断')).mockResolvedValue(pending);
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '重新加载' }));
  expect(await screen.findByRole('heading', { name: '事项 #21' })).toBeVisible();
  expect(vi.mocked(api).mock.calls.map(([path]) => path)).toEqual([
    '/feedback/issues/21',
    '/feedback/issues/21',
  ]);
});

/**
 * 详情内的回读更新核查、处理历史和当前列表，取消转派不触发写入。
 */
it('完成详情中的核查并反映新记录', async () => {
  let stored = assigned;
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/feedback/issues/21'
      ? stored
      : path.startsWith('/feedback/assignees')
        ? page([])
        : page([stored.issue]),
  );
  vi.mocked(mutation).mockImplementation(async <T,>() => {
    const review = {
      version: 3,
      action: 'REVIEWED' as const,
      actor: '陈处理员',
      assignee: null,
      direction: null,
      note: '定位到图表单位设置',
      rootCause: '图表显示单位',
      occurredAt,
    };
    stored = {
      ...stored,
      version: 3,
      latestReview: review,
      activities: [review, ...stored.activities],
    };
    return { targetId: '21', version: 3 } as T;
  });
  mount('/feedback');
  fireEvent.click(await screen.findByRole('button', { name: '办理，事项 #21' }));
  expect(await screen.findByText('技术问题')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '转派反馈' }));
  expect(await screen.findByRole('dialog', { name: '转派反馈' })).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: /取\s*消/ }));
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '核查并确认归因' }));
  fireEvent.click(screen.getByRole('button', { name: '尚未定位' }));
  expect(await screen.findByLabelText('已发现的线索')).toHaveValue('');
  fireEvent.change(screen.getByLabelText('已发现的线索'), {
    target: { value: '定位到图表单位设置' },
  });
  fireEvent.click(screen.getByRole('button', { name: '保存线索' }));
  await waitFor(() =>
    expect(screen.queryByRole('region', { name: '核查并确认归因' })).not.toBeInTheDocument(),
  );
  expect(screen.queryByText('图表显示单位')).not.toBeInTheDocument();
  expect(screen.queryByText('核查线索', { selector: 'summary' })).not.toBeInTheDocument();
  expect(
    screen.queryByText('核实原问题、原回答与实际引用，再确认要处理的对象。'),
  ).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('tab', { name: '记录与回告' }));
  const history = within(screen.getByRole('tabpanel', { name: '记录与回告' }));
  fireEvent.click(history.getByRole('button', { name: /分派事项/ }));
  let record = within(screen.getByRole('dialog', { name: '处理记录详情' }));
  expect(record.getByText('负责人').nextElementSibling).toHaveTextContent('陈处理员');
  expect(record.getByText('分派依据').nextElementSibling).toHaveTextContent('请复核库存展示');
  fireEvent.click(record.getByRole('button', { name: /关\s*闭/ }));
  fireEvent.click(history.getByRole('button', { name: /记录核查/ }));
  record = within(screen.getByRole('dialog', { name: '处理记录详情' }));
  await waitFor(() => expect(record.getByText('定位到图表单位设置')).toBeVisible());
});

/**
 * 提交成功后读取异常时撤下旧表单，重试仅回读当前详情。
 */
it('核查后临时读失败时可重试，避免再次写入', async () => {
  vi.mocked(api)
    .mockResolvedValueOnce(assigned)
    .mockRejectedValueOnce(new Error('读取中断'))
    .mockResolvedValue(assigned);
  vi.mocked(mutation).mockResolvedValue({ targetId: '21', version: 3 });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '核查并确认归因' }));
  fireEvent.click(screen.getByRole('button', { name: '尚未定位' }));
  fireEvent.change(await screen.findByLabelText('已发现的线索'), {
    target: { value: '记录实际结果' },
  });
  fireEvent.click(screen.getByRole('button', { name: '保存线索' }));
  fireEvent.click(await screen.findByRole('button', { name: '重新加载' }));
  expect(await screen.findByRole('heading', { name: '事项 #21' })).toBeVisible();
  expect(mutation).toHaveBeenCalledOnce();
});

/**
 * 独立证据标签对空的反馈记录给出明确空态。
 */
it('查询依据可读取时明确展示空的反馈记录', async () => {
  vi.mocked(api).mockResolvedValue({
    ...pending,
    reports: [],
    direction: 'RETIRED_DIRECTION',
    issue: { ...issue, origin: 'OTHER_ORIGIN', status: 'UNKNOWN' },
  });
  mount('/feedback/21');
  expect(await screen.findByText('UNKNOWN')).toBeVisible();
  expect(screen.getByText('OTHER_ORIGIN')).toBeVisible();
  fireEvent.click(screen.getByRole('tab', { name: '原问题与证据' }));
  expect(screen.getByText('暂无点踩记录')).toBeVisible();
});

/**
 * 结果、复验与回告在详情中分别保留实际记录和当前权限。
 */
it('显示当前复验条件与处理后的回告', async () => {
  const stored: IssueDetail = {
    ...assigned,
    issue: { ...assigned.issue, status: 'PENDING_VERIFICATION' },
    resolution: {
      canSubmitResult: true,
      canVerify: true,
      canResolve: false,
      canCloseOther: true,
      result: {
        version: 3,
        impact: 'QUERY_SAFETY',
        summary: '去掉重复答复',
        checkMethod: '复查原问题',
        reference: '修复提交',
        regression: '核查撤权场景',
        submittedAt: occurredAt,
      },
      verification: {
        version: 4,
        decision: 'PASSED',
        valid: false,
        testScope: '桌面浏览器',
        expected: '只显示一句',
        actual: '实际只显示一句',
        dataBasis: '库存验收记录',
        verifiedAt: occurredAt,
      },
      notice: null,
    },
  };
  vi.mocked(api).mockResolvedValue(stored);
  const { cache } = mount('/feedback/21');
  expect(await screen.findByText('去掉重复答复')).toBeVisible();
  expect(screen.getByText('复验条件已变化，请重新登记')).toBeVisible();
  expect(screen.getByText('核查撤权场景')).toBeVisible();
  expect(
    screen.queryByRole('button', { name: /验证结案并回告|修订处理结果|说明并结案/ }),
  ).not.toBeInTheDocument();
  expect(screen.getByRole('button', { name: '核查并确认归因' })).toBeEnabled();
  const completed = {
    ...stored,
    issue: { ...stored.issue, status: 'RESOLVED' },
    resolution: {
      ...stored.resolution,
      canSubmitResult: false,
      canVerify: false,
      canCloseOther: false,
      notice: { state: 'DELIVERED', sentAt: occurredAt, readAt: occurredAt },
    },
    activities: [{ ...stored.activities[0], action: 'CLOSED', conclusion: '已核查并结案' }],
  };
  vi.mocked(api).mockResolvedValue(completed);
  await act(() => cache.invalidateQueries({ queryKey: ['feedback-issue'] }));
  await screen.findByText('已解决');
  fireEvent.click(screen.getByRole('tab', { name: '记录与回告' }));
  fireEvent.click(screen.getByRole('button', { name: /办理结案/ }));
  await waitFor(() => expect(screen.getByText('已核查并结案')).toBeVisible());
  expect(screen.getByText(/已投递/)).toBeVisible();
  expect(screen.getByText(/已读/)).toBeVisible();
});

/**
 * 自动来源以独立条件查询，分组和回退沿用同一查询入口。
 */
it.each([
  ['NO_PUBLISHED_KNOWLEDGE', '数据源暂无生效知识'],
  ['MISSING_SHARE_UNION', '缺少多取值合并的分子口径'],
])('按知识缺口筛选，进入真实事项的默认分派方向 %s', async (diagnostic, label) => {
  const gap = { ...issue, origin: 'QUERY_KNOWLEDGE_GAP' };
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/feedback/issues/21'
      ? {
          ...pending,
          issue: gap,
          direction: 'KNOWLEDGE',
          reports: [],
          question: { ...pending.question, evidence: null, sql: null },
          incidents: [
            {
              requestId: 'query-gap-1',
              state: 'KNOWLEDGE_INSUFFICIENT',
              phase: 'RETRIEVING',
              diagnostic,
              executionState: 'NOT_SUBMITTED',
              failedAt: occurredAt,
            },
          ],
        }
      : path.startsWith('/feedback/assignees')
        ? page([])
        : page([gap]),
  );
  const { router } = mount();
  await screen.findByRole('button', { name: '办理，事项 #21' });
  fireEvent.click(screen.getByRole('button', { name: '更多筛选' }));
  fireEvent.mouseDown(await screen.findByRole('combobox', { name: '事项来源' }));
  fireEvent.click(await screen.findByRole('option', { name: '问数知识缺口' }));
  fireEvent.click(screen.getByRole('button', { name: /查\s*询/ }));
  await waitFor(() =>
    expect(api).toHaveBeenCalledWith('/feedback/issues?origin=QUERY_KNOWLEDGE_GAP&scope=ALL'),
  );
  fireEvent.click(screen.getByRole('tab', { name: '待我处理' }));
  await waitFor(() => expect(router.state.location.search).toContain('origin=QUERY_KNOWLEDGE_GAP'));
  fireEvent.click(await screen.findByRole('button', { name: '办理，事项 #21' }));
  expect(await screen.findByRole('heading', { name: '为这条反馈分派负责人' })).toBeVisible();
  fireEvent.click(screen.getByRole('tab', { name: '原问题与证据' }));
  expect(within(screen.getByRole('region', { name: '问数诊断' })).getByText(label)).toBeVisible();
  expect(screen.getByText('query-gap-1')).toBeVisible();
  expect(screen.getByText('理解问题或检索知识')).toBeVisible();
  expect(screen.getByText('未执行')).toBeVisible();
  expect(screen.queryByText('点踩原因')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '分派负责人' }));
  const assignment = within(await screen.findByRole('dialog', { name: '分派反馈负责人' }));
  expect(assignment.getByRole('combobox', { name: '反馈负责人' })).toBeEnabled();
  expect(assignment.queryByLabelText('初步方向')).not.toBeInTheDocument();
});

/**
 * 技术协调者可看执行未知等有限诊断，原问、参数和连接错误保持受限。
 */
it('技术失败的受限详情保留可分派的状态证据', async () => {
  vi.mocked(api).mockResolvedValue({
    ...pending,
    issue: { ...issue, origin: 'QUERY_TECHNICAL_FAILURE' },
    direction: 'TECHNICAL',
    evidenceRestricted: true,
    question: null,
    reports: [],
    incidents: [
      {
        requestId: 'query-error-1',
        state: 'TECHNICAL_FAILURE',
        phase: 'EXECUTING',
        diagnostic: 'SOURCE_EXECUTION_UNCERTAIN',
        executionState: 'UNKNOWN',
        failedAt: occurredAt,
      },
      {
        requestId: 'query-error-2',
        state: 'TECHNICAL_FAILURE',
        phase: 'CHECKING',
        diagnostic: 'MODEL_RATE_LIMIT',
        executionState: 'NOT_SUBMITTED',
        failedAt: occurredAt,
      },
    ],
  });
  mount('/feedback/21');
  expect(await screen.findByText('技术失败')).toBeVisible();
  fireEvent.click(screen.getByRole('tab', { name: '原问题与证据' }));
  expect(screen.getByText('当前无权查看原问题与业务证据')).toBeVisible();
  expect(screen.getByText('源端执行状态待核实')).toBeVisible();
  expect(screen.getByText('模型服务限流')).toBeVisible();
  expect(screen.getByText('执行查询')).toBeVisible();
  expect(screen.getByRole('button', { name: '分派负责人' })).toBeEnabled();
});

/**
 * 同一事项中两位负责人各有任务入口，提交结果后等待需要的复验。
 */
it('区分治理和技术的任务操作及历史归属', async () => {
  const unresolved: Resolution = {
    canResolve: false,
    canCloseOther: false,
    canVerify: false,
    canSubmitResult: false,
    result: null,
    verification: null,
    notice: null,
  };
  const knowledge: FeedbackTask = {
    id: 1,
    status: 'IN_PROGRESS',
    direction: 'KNOWLEDGE',
    scope: '核对可售库存定义',
    assigneeId: '8',
    assigneeName: '治理员',
    canReview: false,
    canAssign: true,
    canChangeStatus: true,
    progress: null,
    resolution: { ...unresolved, canSubmitKnowledge: true },
  };
  const technical: FeedbackTask = {
    ...knowledge,
    id: 6,
    status: 'SUBMITTED',
    direction: 'TECHNICAL',
    scope: null,
    assigneeId: '7',
    assigneeName: '技术员',
    canReview: true,
    resolution: {
      ...unresolved,
      canVerify: true,
      canSubmitResult: true,
      result: {
        version: 5,
        impact: 'DISPLAY',
        summary: '库存单位改为箱',
        checkMethod: '核对结果页',
        reference: null,
        regression: null,
        submittedAt: occurredAt,
      },
    },
  };
  vi.mocked(api).mockResolvedValue({
    ...assigned,
    resolution: unresolved,
    tasks: [knowledge, technical],
    activities: [
      {
        ...assigned.activities[0],
        action: 'TASK_CANCELLED',
        taskId: 3,
        rootCause: '其他任务已覆盖',
      },
    ],
  });
  mount('/feedback/21');

  const governanceTask = within(await screen.findByRole('row', { name: /业务知识 · 任务 #1/ }));
  const technicalTask = within(screen.getByRole('row', { name: /技术问题 · 任务 #6/ }));
  expect(governanceTask.getByText('治理员')).toBeVisible();
  fireEvent.click(governanceTask.getByRole('button', { name: /业务知识 · 任务 #1/ }));
  expect(screen.getByRole('link', { name: '发布与版本' })).toBeVisible();
  expect(screen.getByRole('button', { name: '提交治理结果' })).toBeEnabled();
  fireEvent.click(technicalTask.getByRole('button', { name: /技术问题 · 任务 #6/ }));
  expect(technicalTask.getByRole('button')).toHaveAttribute('aria-pressed', 'true');
  expect(governanceTask.getByRole('button')).toHaveAttribute('aria-pressed', 'false');
  expect(screen.queryByText('当前任务', { exact: true })).not.toBeInTheDocument();
  expect(technicalTask.getByText('技术员')).toBeVisible();
  expect(screen.getByRole('button', { name: '修订处理结果' })).toBeEnabled();
  fireEvent.click(screen.getByText('查看处理记录'));
  expect(screen.getByText('库存单位改为箱')).toBeVisible();
  expect(screen.queryByRole('button', { name: '验证结案并回告' })).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '登记人工复验' }));
  await waitFor(() =>
    expect(screen.getByRole('dialog', { name: '登记人工复验 · 任务 #6' })).toBeVisible(),
  );
  fireEvent.click(
    within(screen.getByRole('dialog', { name: '登记人工复验 · 任务 #6' })).getByRole('button', {
      name: /取\s*消/,
    }),
  );

  fireEvent.click(screen.getByRole('tab', { name: '记录与回告' }));
  fireEvent.click(screen.getByRole('button', { name: /取消任务 · 任务 #3/ }));
  await waitFor(() => expect(screen.getByText('其他任务已覆盖')).toBeVisible());
});

/**
 * 等待生效时用任务的最新进展开启办理，切换阶段不会丢失已填写的记录。
 */
it('等待生效的任务回填进展并保留阶段切换前的内容', async () => {
  const waiting: IssueDetail = {
    ...assigned,
    tasks: [
      {
        id: 2,
        status: 'IN_PROGRESS',
        direction: 'TECHNICAL',
        assigneeId: '7',
        assigneeName: '技术员',
        scope: null,
        canReview: true,
        canAssign: false,
        canChangeStatus: false,
        waitingExternal: true,
        progress: { workDone: '变更已完成核对', nextStep: '发布后检查原问题' },
        resolution: {
          canSubmitResult: true,
          canResolve: false,
          canCloseOther: false,
          canVerify: false,
          result: null,
          verification: null,
          notice: null,
        },
      } satisfies FeedbackTask,
    ],
    // 其他任务的二十条更新已经把原进展挤出事项历史。
    activities: Array.from({ length: 20 }, (_, index) => {
      // 给其他任务独立的核查版本，当前任务没有留在历史窗口中。
      return { ...assigned.activities[0], version: 23 - index, action: 'TASK_REVIEWED', taskId: 3 };
    }),
  };
  vi.mocked(api).mockResolvedValue(waiting);
  const { cache } = mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '技术问题 · 任务 #2' }));
  expect(screen.getByText('发布后检查原问题')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '更新进展' }));
  const dialog = within(await screen.findByRole('dialog', { name: '技术处理 · 任务 #2' }));
  const stages = within(dialog.getByRole('radiogroup', { name: '目前进展' }));
  expect(stages.getByRole('radio', { name: '等待修复生效' })).toBeChecked();
  expect(await dialog.findByRole('textbox', { name: '已做工作' })).toHaveValue('变更已完成核对');
  expect(await dialog.findByRole('textbox', { name: '下一步安排' })).toHaveValue(
    '发布后检查原问题',
  );
  fireEvent.click(stages.getByRole('radio', { name: '已修复并生效' }));
  await waitFor(() => expect(dialog.getByRole('button', { name: '提交处理结果' })).toBeVisible());
  fireEvent.click(stages.getByRole('radio', { name: '等待修复生效' }));
  expect(await dialog.findByRole('textbox', { name: '下一步安排' })).toHaveValue(
    '发布后检查原问题',
  );
  expect(mutation).not.toHaveBeenCalled();

  // 读取权限变化后，仍可办理但不能继续展示先前预填的正文。
  vi.mocked(api).mockResolvedValue({
    ...waiting,
    evidenceRestricted: true,
    tasks: waiting.tasks?.map((item) => {
      // 仍保留进展存在的事实，只将受限正文置空。
      return { ...item, progress: { workDone: null, nextStep: null } };
    }),
  });
  await act(() => cache.invalidateQueries({ queryKey: ['feedback-issue'] }));
  await waitFor(() => {
    const restricted = within(screen.getByRole('dialog', { name: '技术处理 · 任务 #2' }));
    expect(restricted.getByRole('textbox', { name: '已做工作' })).toHaveValue('');
    expect(restricted.getByRole('textbox', { name: '下一步安排' })).toHaveValue('');
  });
});

/**
 * 系统返回的当前关联和办理权限，单个用例按动作补齐差异。
 */
const followUp: FeedbackLifecycle = {
  mainIssueId: null,
  memberIssueIds: [],
  supplementTargets: [],
  supplements: [],
  canMerge: false,
  canUnmerge: false,
  canReopen: false,
  completionRound: 1,
  noticeRounds: [],
};

/**
 * 两阶段核对会固定主事项当时的版本，回退后可以改依据。
 */
it('核对同源主事项后才能确认合并', async () => {
  const main = {
    ...assigned,
    version: 8,
    issue: {
      ...assigned.issue,
      id: '22',
      summary: '问数执行失败',
      preview: {
        // 主事项取原问时间，区别于办理时间。
        question: '冷藏饮料还有多少库存？',
        asker: '王明',
        askedAt: '2026-12-14T01:15:00Z',
      },
    },
  };
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/feedback/issues?')) {
      // 同名受限项不能复用相邻候选的原问和姓名。
      return page([main.issue, { ...main.issue, id: '23', preview: null }, assigned.issue]);
    }
    if (path === '/feedback/issues/22') return main;
    return { ...assigned, lifecycle: { ...followUp, canMerge: true } };
  });
  vi.mocked(mutation).mockResolvedValue({ version: 3 });
  mount('/feedback/21');
  // 看完原问题和证据后，直接从当前页签打开合并弹窗。
  fireEvent.click(await screen.findByRole('tab', { name: '原问题与证据' }));
  fireEvent.click(await screen.findByRole('button', { name: '合并重复事项' }));
  const dialog = within(await screen.findByRole('dialog', { name: '合并重复事项' }));
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: '同源主事项' }));
  const option = await screen.findByRole('option', { name: /#22 · 冷藏饮料还有多少库存？/ });
  expect(option).toHaveTextContent('问数执行失败 · 王明 · 2026-12-14 09:15 · 处理中');
  expect(screen.getByRole('option', { name: /#23 · 问数执行失败/ })).not.toHaveTextContent('王明');
  expect(screen.queryByRole('option', { name: /#21/ })).toBeNull();
  await waitFor(() => expect(option).toBeVisible());
  fireEvent.click(option);
  fireEvent.change(dialog.getByLabelText('相同根因和处理范围的依据'), {
    target: { value: '同一展示问题' },
  });
  await waitFor(() => expect(dialog.getByRole('button', { name: '核对合并范围' })).toBeEnabled());
  fireEvent.click(dialog.getByRole('button', { name: '核对合并范围' }));
  await waitFor(() => expect(api).toHaveBeenCalledWith('/feedback/issues/22'));
  expect(await dialog.findByText('保留为主事项')).toBeVisible();
  expect(dialog.getByText('合并到主事项')).toBeVisible();
  expect(dialog.getByText('#22').parentElement).toHaveTextContent('冷藏饮料还有多少库存？');
  expect(dialog.getByText('#22').parentElement).toHaveTextContent('问数执行失败');
  expect(dialog.getByText('#21')).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByRole('button', { name: '返回修改' }));
  expect(dialog.getByLabelText('相同根因和处理范围的依据')).toHaveValue('同一展示问题');
  fireEvent.click(dialog.getByRole('button', { name: '核对合并范围' }));
  fireEvent.click(await dialog.findByRole('button', { name: '确认合并' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/feedback/issues/21/merges',
      'POST',
      { expectedVersion: 2, targetId: '22', targetVersion: 8, reason: '同一展示问题' },
      'feedback.assign',
      expect.any(String),
    ),
  );
});

/**
 * 模拟缓存仍在但权限已变化，首屏核权和已选项刷新失败都不能沿用旧正文。
 */
it('合并候选重新核权期间和失败后不展示旧原问', async () => {
  const candidate = {
    ...assigned.issue,
    id: '22',
    summary: '问数执行失败',
    preview: {
      // 旧原问不能由下拉组件的已选标签缓存恢复。
      question: '上周退款总额是多少？',
      asker: '王明',
      askedAt: '2026-12-14T01:15:00Z',
    },
  };
  const result = page([candidate]);
  let release!: (value: typeof result) => void;
  const pendingList = new Promise<typeof result>((resolve) => {
    // 主动控制服务器完成核权的时机。
    release = resolve;
  });
  let denied = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/feedback/issues?')) {
      // 首次打开先等待，后续刷新返回拒绝。
      if (denied) throw new ApiError(403001, '无权查看');
      return pendingList;
    }
    return { ...assigned, lifecycle: { ...followUp, canMerge: true } };
  });
  const { cache } = mount('/feedback/21');
  const queryKey = ['feedback-merge-candidates', issue.sourceId, ''];
  cache.setQueryData(queryKey, result);
  fireEvent.click(await screen.findByRole('button', { name: '合并重复事项' }));
  const dialog = within(await screen.findByRole('dialog', { name: '合并重复事项' }));
  const select = dialog.getByRole('combobox', { name: '同源主事项' });
  fireEvent.mouseDown(select);
  await waitFor(() => expect(screen.getByText('正在读取主事项')).toBeVisible());
  expect(screen.queryByText(/上周退款总额/)).toBeNull();

  // 本次授权成功后才可选择原问。
  release(result);
  fireEvent.click(await screen.findByRole('option', { name: /上周退款总额/ }));
  expect(dialog.getByText(/上周退款总额/)).toBeVisible();
  denied = true;
  await act(() => cache.invalidateQueries({ queryKey }));
  await waitFor(() => expect(dialog.queryByText(/上周退款总额/)).toBeNull());
  fireEvent.mouseDown(select);
  await waitFor(() => expect(screen.getByText('主事项读取失败')).toBeVisible());
  expect(screen.queryByRole('option', { name: /王明/ })).toBeNull();
});

/**
 * 下拉搜索将原问片段交给服务端，允许命中默认候选页之外的事项。
 */
it('合并时可以搜索原问题并保留同问不同类型的候选', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/feedback/issues?')) {
      // 模拟只有按原问搜索才会返回的两条同问反馈。
      const keyword = new URL(path, 'http://feedback.test').searchParams.get('keyword');
      if (keyword !== '退款总额') return page([]);
      const preview = { question: '退款总额是多少？', asker: '王明', askedAt: occurredAt };
      return page([
        { ...assigned.issue, id: '51', summary: '问数执行失败', preview },
        { ...assigned.issue, id: '52', summary: '问数回答收到反馈', preview },
      ]);
    }
    return { ...assigned, lifecycle: { ...followUp, canMerge: true } };
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '合并重复事项' }));
  const select = await screen.findByRole('combobox', { name: '同源主事项' });
  fireEvent.mouseDown(select);
  fireEvent.change(select, { target: { value: '退款总额' } });
  const failed = await screen.findByRole('option', {
    name: /#51 · 退款总额是多少？.*问数执行失败/,
  });
  await waitFor(() => expect(failed).toBeVisible());
  expect(
    screen.getByRole('option', { name: /#52 · 退款总额是多少？.*问数回答收到反馈/ }),
  ).toBeVisible();
});

/**
 * 相似建议由处理人主动领取，选中候选不提交任何办理动作。
 */
it('在人工合并表单内查找并选择同源相似候选', async () => {
  const path = '/feedback/issues/21/similarity';
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/feedback/issues?')) {
      // 手动下拉与相似候选可能包含同一个事项。
      return page([{ ...assigned.issue, id: '22', summary: '候选事项' }]);
    }
    if (url === path) {
      // 模型结果只提供审查对象。
      return [
        {
          id: '22',
          summary: '问数回答收到反馈',
          status: 'PENDING_ASSIGNMENT',
          question: '上月接诊量是多少？',
          asker: '李华',
          askedAt: '2026-12-14T02:15:00Z',
        },
      ];
    }
    return { ...assigned, lifecycle: { ...followUp, canMerge: true } };
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '合并重复事项' }));
  const dialog = within(await screen.findByRole('dialog', { name: '合并重复事项' }));
  expect(api).not.toHaveBeenCalledWith(path, expect.anything());
  fireEvent.click(dialog.getByRole('button', { name: '查找相似事项' }));
  const status = await dialog.findByText('找到 1 条相似候选');
  await waitFor(() => expect(status).toBeVisible());
  expect(api).toHaveBeenCalledWith(path, { method: 'POST' });
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: '同源主事项' }));
  fireEvent.click(
    await screen.findByRole('option', {
      name: /#22 · 上月接诊量是多少？.*问数回答收到反馈 · 李华 · 2026-12-14 10:15 · 待分派/,
    }),
  );
  expect(dialog.getByLabelText('相同根因和处理范围的依据')).toHaveValue('');
  // 搜索后清空关键词，仅保留重新核权后的公开摘要，不能恢复旧推荐原文。
  const select = dialog.getByRole('combobox', { name: '同源主事项' });
  fireEvent.mouseDown(select);
  fireEvent.change(select, { target: { value: '22' } });
  await waitFor(() => expect(dialog.queryByText('找到 1 条相似候选')).toBeNull());
  fireEvent.change(select, { target: { value: '' } });
  await screen.findByRole('option', { name: /#22 · 候选事项/ });
  expect(screen.queryByText(/上月接诊量是多少/)).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 后台面板把补充、纠正和重开交给对应接口，保留确切的事项引用。
 */
it.each([
  ['请求用户补充', '需要补充的业务信息', 'supplement-requests', 'feedback.process'],
  ['纠正合并', '纠正依据', 'merge-corrections', 'feedback.assign'],
  ['凭新证据重开', '新证据或同范围复发依据', 'reopens', 'feedback.process'],
])('提交事项动作 %s', async (label, field, path, permission) => {
  const lifecycle: FeedbackLifecycle = {
    ...followUp,
    mainIssueId: path === 'merge-corrections' ? '22' : null,
    memberIssueIds: ['23'],
    canUnmerge: path === 'merge-corrections',
    canReopen: path === 'reopens',
    supplementTargets:
      path === 'supplement-requests'
        ? [{ issueId: '23', requestId: 'answer-23', name: '原提问人', question: '库存业务日' }]
        : [],
    supplements: [
      {
        id: 'follow-23',
        issueId: '23',
        prompt: '核对批次',
        answer: '已核对',
        requestedAt: occurredAt,
        answeredAt: occurredAt,
      },
      {
        id: 'follow-restricted',
        issueId: '24',
        prompt: null,
        answer: null,
        requestedAt: occurredAt,
        answeredAt: null,
      },
    ],
  };
  vi.mocked(api).mockResolvedValue({
    ...assigned,
    issue: path === 'reopens' ? { ...assigned.issue, status: 'RESOLVED' } : assigned.issue,
    lifecycle,
  });
  vi.mocked(mutation).mockResolvedValue({ version: 3 });
  mount('/feedback/21?scope=OWNED');
  expect(await screen.findByRole('link', { name: '原事项 #23' })).toHaveAttribute(
    'href',
    '/feedback/23?scope=OWNED',
  );
  expect(screen.getByText('已收到补充')).toBeVisible();
  expect(screen.getByText('等待用户补充')).toBeVisible();
  if (path === 'reopens') fireEvent.click(screen.getByRole('tab', { name: '记录与回告' }));
  if (lifecycle.mainIssueId)
    expect(screen.getByRole('link', { name: '查看主事项 #22' })).toBeVisible();
  const trigger =
    path === 'supplement-requests'
      ? within(screen.getByRole('region', { name: '当前反馈办理流程' })).getByRole('button', {
          name: label,
        })
      : await screen.findByRole('button', { name: label });
  fireEvent.click(trigger);
  const dialog = within(await screen.findByRole('dialog', { name: label }));
  fireEvent.change(dialog.getByLabelText(field), { target: { value: '已核实事项依据' } });
  fireEvent.click(dialog.getByRole('button', { name: label }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/feedback/issues/21/' + path,
      'POST',
      path === 'supplement-requests'
        ? { expectedVersion: 2, requestId: 'answer-23', prompt: '已核实事项依据' }
        : { expectedVersion: 2, reason: '已核实事项依据' },
      permission,
      expect.any(String),
    ),
  );
});

/**
 * 浏览器离开记录页签时同时关闭只读弹窗，前进不再自动打开上一条记录。
 */
it('查看处理记录详情后退到证据页时收起弹窗', async () => {
  vi.mocked(api).mockResolvedValue(assigned);
  const { router } = mount('/feedback/21?tab=evidence');
  fireEvent.click(await screen.findByRole('tab', { name: '记录与回告' }));
  fireEvent.click(within(screen.getByRole('list', { name: '操作记录' })).getByRole('button'));
  const dialog = await screen.findByRole('dialog', { name: '处理记录详情' });
  await waitFor(() => expect(dialog).toBeVisible());
  await act(async () => router.navigate(-1));
  expect(screen.getByRole('tab', { name: '原问题与证据', selected: true })).toBeVisible();
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  await act(async () => router.navigate(1));
  expect(screen.getByRole('tab', { name: '记录与回告', selected: true })).toBeVisible();
  expect(screen.queryByRole('dialog')).toBeNull();
});

/**
 * 重开后回看原轮次，两条合并回告的送达及受限情况独立展示。
 */
it('在记录页回看合并依据与以往回告轮次', async () => {
  vi.mocked(api).mockResolvedValue({
    ...assigned,
    lifecycle: {
      ...followUp,
      completionRound: 2,
      noticeRounds: [
        {
          round: 1,
          total: 4,
          pending: 1,
          delivered: 2,
          restricted: 1,
          suppressed: 1,
          readCount: 1,
        },
      ],
    },
    activities: [
      { ...assigned.activities[0], action: 'REOPENED', completionRound: 2, relatedIssueId: '22' },
      {
        ...assigned.activities[0],
        action: 'CLOSED',
        completionRound: 1,
        closureCode: 'DEFINITION_CONFIRMED',
      },
      {
        ...assigned.activities[0],
        action: 'CLOSED',
        completionRound: 2,
        closureCode: 'RESOLVED',
      },
    ],
  });
  const search = '?scope=ALL&sourceId=17&pageNum=2';
  mount('/feedback/21' + search);
  fireEvent.click(await screen.findByRole('tab', { name: '记录与回告' }));
  expect(screen.getByText('第 1 轮回告')).toBeVisible();
  expect(screen.getByText('送达 2/4，已读 1')).toBeVisible();
  expect(screen.getByText('待投递 1')).toBeVisible();
  expect(screen.getByText('无法投递 1')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: /重开事项 · 第 2 轮/ }));
  let record = within(screen.getByRole('dialog', { name: '处理记录详情' }));
  // 关联事项从办理页打开，队列范围保留，记录页签不跟随。
  expect(record.getByRole('link', { name: '#22' })).toHaveAttribute(
    'href',
    '/feedback/22' + search,
  );
  fireEvent.click(record.getByRole('button', { name: /关\s*闭/ }));
  fireEvent.click(screen.getByRole('button', { name: /办理结案 · 第 1 轮/ }));
  record = within(screen.getByRole('dialog', { name: '处理记录详情' }));
  await waitFor(() => expect(record.getByText('按现有口径确认无误')).toBeVisible());
  fireEvent.click(record.getByRole('button', { name: /关\s*闭/ }));
  fireEvent.click(screen.getByRole('button', { name: /办理结案 · 第 2 轮/ }));
  record = within(screen.getByRole('dialog', { name: '处理记录详情' }));
  await waitFor(() => expect(record.getByText('已解决')).toBeVisible());
});

/**
 * 重开依据在版本冲突后保留，重新读取并确认后使用最新版本。
 */
it('重开冲突后重新核对事项版本并保留依据', async () => {
  let version = 2;
  vi.mocked(api).mockImplementation(async () => ({
    ...assigned,
    version,
    issue: { ...assigned.issue, status: 'RESOLVED' },
    lifecycle: { ...followUp, canReopen: true },
  }));
  vi.mocked(mutation)
    .mockRejectedValueOnce(new ApiError(409001, '事项已更新'))
    .mockResolvedValue({ version: 4 });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('tab', { name: '记录与回告' }));
  fireEvent.click(await screen.findByRole('button', { name: '凭新证据重开' }));
  const dialog = within(await screen.findByRole('dialog', { name: '凭新证据重开' }));
  fireEvent.change(dialog.getByLabelText('新证据或同范围复发依据'), {
    target: { value: '同一库存范围再次复发' },
  });
  fireEvent.click(dialog.getByRole('button', { name: '凭新证据重开' }));
  const latest = await dialog.findByRole('button', { name: '读取最新版本' });
  expect(dialog.getByRole('button', { name: '凭新证据重开' })).toBeDisabled();
  version = 3;
  fireEvent.click(latest);
  await waitFor(() => expect(dialog.getByRole('button', { name: '凭新证据重开' })).toBeEnabled());
  expect(dialog.getByLabelText('新证据或同范围复发依据')).toHaveValue('同一库存范围再次复发');
  fireEvent.click(dialog.getByRole('button', { name: '凭新证据重开' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenLastCalledWith(
      '/feedback/issues/21/reopens',
      'POST',
      { expectedVersion: 3, reason: '同一库存范围再次复发' },
      'feedback.process',
      expect.any(String),
    ),
  );
});

/**
 * 纠正合并的回包未知时，即使当前已显示独立事项，仍可核对同一原命令。
 */
it('纠正合并回包未知时保持原命令重试', async () => {
  let merged = true;
  vi.mocked(api).mockImplementation(async () => ({
    ...assigned,
    lifecycle: { ...followUp, canUnmerge: merged, mainIssueId: merged ? '22' : null },
  }));
  vi.mocked(mutation)
    .mockRejectedValueOnce(new Error('网络中断'))
    .mockResolvedValue({ version: 3 });
  const { cache } = mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '纠正合并' }));
  const dialog = within(await screen.findByRole('dialog', { name: '纠正合并' }));
  fireEvent.change(dialog.getByLabelText('纠正依据'), { target: { value: '库存范围不一致' } });
  fireEvent.click(dialog.getByRole('button', { name: '纠正合并' }));
  const retry = await dialog.findByRole('button', { name: '核对并重试' });
  expect(dialog.getByLabelText('纠正依据')).toBeDisabled();
  merged = false;
  await act(() => cache.invalidateQueries({ queryKey: ['feedback-issue', '21'] }));
  expect(retry).toBeEnabled();
  fireEvent.click(retry);
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(2));
  expect(vi.mocked(mutation).mock.calls[0]).toEqual(vi.mocked(mutation).mock.calls[1]);
});

/**
 * 合并态属于结案回看，切回待我处理时清除原先的合并态筛选。
 */
it('合并态只保留在可用的反馈分组筛选中', async () => {
  vi.mocked(api).mockResolvedValue(page([]));
  const { router } = mount(
    '/feedback?scope=CLOSED&status=MERGED&keyword=库存&pageNum=2&pageSize=20',
  );
  const status = await screen.findByRole('combobox', { name: '事项状态' });
  fireEvent.mouseDown(status);
  const merged = await screen.findByRole('option', { name: '已合并' });
  await waitFor(() => expect(merged).toBeVisible());
  expect(screen.queryByRole('option', { name: '待补充' })).not.toBeInTheDocument();
  fireEvent.keyDown(status, { key: 'Escape' });
  fireEvent.click(screen.getByRole('tab', { name: '待我处理' }));
  // 切组清除不适用的状态并从第一页读，保留已应用关键词和每页条数。
  const next = new URLSearchParams(router.state.location.search);
  expect(next.get('status')).toBeNull();
  expect(next.get('pageNum')).toBeNull();
  expect(next.get('scope')).toBe('MINE');
  expect(next.get('keyword')).toBe('库存');
  expect(next.get('pageSize')).toBe('20');
});

/**
 * 负责人处置指定原事项的待补充请求，历史保留结果和实际依据。
 */
it.each([
  ['撤回补充请求', 'WITHDRAWN', '已撤回补充请求'],
  ['无法取得补充', 'UNAVAILABLE', '无法取得补充'],
] as const)('主负责人可%s并继续办理', async (choice, disposition, label) => {
  const request = {
    id: 'follow-23',
    issueId: '23',
    prompt: '核对库存业务日',
    answer: null,
    requestedAt: occurredAt,
    answeredAt: null,
  };
  let submitted = false;
  vi.mocked(api).mockImplementation(async () => ({
    ...assigned,
    issue: { ...assigned.issue, status: submitted ? 'IN_PROGRESS' : 'PENDING_SUPPLEMENT' },
    lifecycle: {
      ...followUp,
      canDisposeSupplement: true,
      memberIssueIds: ['23'],
      supplements: [
        submitted
          ? {
              ...request,
              disposition,
              dispositionReason: '原账号已停用',
              disposedAt: occurredAt,
            }
          : request,
      ],
    },
  }));
  vi.mocked(mutation).mockImplementation(async () => {
    // 接口成功后，详情重读持久化结果。
    submitted = true;
    return { version: 3 };
  });
  mount('/feedback/21');
  fireEvent.click(await screen.findByRole('button', { name: '处置补充请求' }));
  const dialog = within(await screen.findByRole('dialog', { name: '处置补充请求' }));
  await waitFor(() => expect(dialog.getByText('核对库存业务日')).toBeVisible());
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: '处置方式' }));
  const option = await screen.findByRole('option', { name: choice });
  await waitFor(() => expect(option).toBeVisible());
  fireEvent.click(option);
  fireEvent.change(dialog.getByLabelText('处置原因'), { target: { value: '原账号已停用' } });
  fireEvent.click(dialog.getByRole('button', { name: '处置补充请求' }));
  const supplements = within(screen.getByRole('region', { name: '用户补充' }));
  expect(await supplements.findByText(label)).toBeVisible();
  expect(screen.getByText('处置原因：原账号已停用')).toBeVisible();
  await waitFor(() =>
    expect(screen.queryByRole('button', { name: '处置补充请求' })).not.toBeInTheDocument(),
  );
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/21/supplement-requests/follow-23/dispositions',
    'POST',
    { expectedVersion: 2, disposition, reason: '原账号已停用' },
    'feedback.process',
    expect.any(String),
  );
});
