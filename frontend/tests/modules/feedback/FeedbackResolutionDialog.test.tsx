import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { MemoryRouter } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import {
  FeedbackResolutionDialog,
  type ResolutionAction,
} from '../../../src/modules/feedback/FeedbackResolutionDialog';
import type { FeedbackTask, IssueDetail } from '../../../src/modules/feedback/types';

// 只替换传输，与正式弹窗共用实际校验、预览及焦点行为。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/** 固定当前版本，使重试和并发校验可精确断言。 */
const detail: IssueDetail = {
  version: 4,
  direction: 'TECHNICAL',
  canAssign: true,
  canReview: false,
  reports: [],
  evidenceRestricted: false,
  question: null,
  latestReview: null,
  activities: [],
  issue: {
    id: '8',
    sourceId: '1',
    sourceName: '库存',
    origin: 'USER_DISLIKE',
    status: 'PENDING_VERIFICATION',
    assigneeId: '7',
    assigneeName: '处理员',
    updatedAt: '2026-11-22T10:00:00Z',
  },
  resolution: {
    canSubmitResult: true,
    canVerify: true,
    canResolve: true,
    canCloseOther: true,
    result: null,
    verification: null,
    notice: null,
  },
};
const preview = {
  version: 4,
  recipientId: '9',
  recipientName: '原提问用户',
  template: 'RESOLVED_ASK',
  message: '你提交的反馈已完成处理并通过复验。',
};

/** 已确认归因的最小工作区，补足与实际页一致的阶段和权限。 */
const guided = {
  scopeVersion: 4,
  canWork: true,
  canAssign: true,
  canReview: true,
  steps: [],
  checks: [],
};

/**
 * 每次提交前独立准备处理结论的影响预览和提交版本。
 */
beforeEach(() => {
  vi.mocked(api).mockReset().mockResolvedValue(preview);
  vi.mocked(mutation).mockReset().mockResolvedValue({ targetId: '8', version: 5 });
});

/**
 * 已确认预期行为时，预览与回告统一使用现有口径已确认的原因。
 */
it('预期行为的结案原因沿用确认归因', async () => {
  const { dialog } = await mount('explain', {
    ...detail,
    knowledgeWorkflow: { ...guided, route: 'EXPECTED', currentStep: 'EXPLAIN' },
  });
  expect(dialog.getByText('按现有口径确认无误')).toBeVisible();
  fireEvent.change(dialog.getByLabelText('结案结论'), { target: { value: '核查与现有规则一致' } });
  fireEvent.change(dialog.getByLabelText('结案依据'), {
    target: { value: '已核对原口径和实际记录' },
  });
  fireEvent.click(dialog.getByRole('button', { name: /核对|预览/ }));
  await waitFor(() =>
    expect(api).toHaveBeenCalledWith(expect.stringContaining('reason=DEFINITION_CONFIRMED')),
  );
});

/**
 * 关联曾复验失败的版本时展示失败事实，并拦截重复依据。
 */
it('改选更早失败的版本时核对它自己的历史并拦截重复依据', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.endsWith('/12/retry-evidence')) {
      // 最近一次失败仍是初次打开时的默认版本。
      return { actual: '跨月退货仍漏扣', dataBasis: '最近台账', usedEvidence: ['最近台账'] };
    }
    if (path.endsWith('/11/retry-evidence')) {
      // 改选较早版本后只回看该版本的失败和用过的证据。
      return {
        actual: '退货归属月份有误',
        dataBasis: '旧口径台账',
        usedEvidence: ['旧口径台账', '更早的凭证'],
      };
    }
    if (path.endsWith('/13/retry-evidence')) return null;
    return {
      items: [
        { id: '11', title: '库存口径', revision: 3, availability: 'AVAILABLE' },
        { id: '12', title: '库存口径', revision: 4, availability: 'AVAILABLE' },
        { id: '13', title: '库存口径', revision: 5, availability: 'AVAILABLE' },
      ],
    };
  });
  const { dialog } = await mount('knowledge', {
    ...detail,
    knowledgeWorkflow: { ...guided, route: 'EXISTING', currentStep: 'EXISTING' },
    resolution: {
      ...detail.resolution!,
      canSubmitKnowledge: true,
      result: {
        version: 2,
        impact: 'KNOWLEDGE',
        summary: '库存口径',
        checkMethod: '上月截图',
        reference: null,
        regression: null,
        submittedAt: detail.issue.updatedAt,
        knowledgeBindingId: '12',
      },
      verification: {
        version: 3,
        decision: 'FAILED',
        valid: false,
        testScope: null,
        expected: null,
        actual: '跨月退货仍漏扣',
        dataBasis: '旧口径台账',
        verifiedAt: detail.issue.updatedAt,
      },
    },
  });
  expect(await dialog.findByText('跨月退货仍漏扣')).toBeVisible();
  await select('已发布版本', '库存口径 · r5');
  expect(await dialog.findByLabelText('原问题的覆盖依据')).toBeVisible();
  expect(dialog.queryByText('跨月退货仍漏扣')).not.toBeInTheDocument();
  await select('已发布版本', '库存口径 · r3');
  expect(await dialog.findByText('退货归属月份有误')).toBeVisible();
  expect(dialog.getByText('旧口径台账')).toBeVisible();
  fireEvent.change(dialog.getByLabelText('补齐的知识'), { target: { value: '覆盖退货入账月份' } });
  const basis = dialog.getByLabelText('新的复验依据');
  fireEvent.change(basis, { target: { value: '更早的凭证' } });
  fireEvent.click(dialog.getByRole('button', { name: /提交/ }));
  expect(await dialog.findByText(/已经用于本版本复验/)).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.change(basis, { target: { value: '新增跨月退回凭证' } });
  fireEvent.click(dialog.getByRole('button', { name: /提交/ }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/feedback/issues/8/knowledge-results',
      'POST',
      expect.objectContaining({ bindingId: '11', checkMethod: '新增跨月退回凭证' }),
      'feedback.process',
      expect.any(String),
    ),
  );
});

/**
 * 为每次实际表单打开独立缓存和可观察父级回调。
 */
async function mount(
  kind: ResolutionAction,
  issue = detail,
  task?: FeedbackTask,
  knowledgeRoute?: 'GOVERNANCE' | 'KNOWLEDGE',
) {
  const close = vi.fn();
  const refresh = vi.fn<() => Promise<IssueDetail | undefined>>().mockResolvedValue(issue);
  const cache = new QueryClient();
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <MemoryRouter>
            <FeedbackResolutionDialog
              detail={issue}
              kind={kind}
              task={task}
              knowledgeRoute={knowledgeRoute}
              close={close}
              refresh={refresh}
            />
          </MemoryRouter>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  await waitFor(() => expect(screen.getByRole('dialog')).toBeVisible());
  return { close, refresh, dialog: within(screen.getByRole('dialog')) };
}

/**
 * 治理复验失败必须明确是口径返工还是返回哪一个受影响章节。
 */
it.each([
  ['RESULT_DELIVERED', '已返回结果'],
  ['WAITING', '待澄清'],
  ['WAIT_EXPIRED', '澄清已到期'],
])('原问复验为 %s 时可登记未通过并退回指定章节', async (state, statusText) => {
  vi.mocked(api).mockResolvedValue({ state });
  const guided: IssueDetail = {
    ...detail,
    knowledgeWorkflow: {
      route: 'GOVERNANCE',
      currentStep: 'VERIFY',
      scopeVersion: 3,
      canWork: true,
      canAssign: true,
      canReview: false,
      steps: [],
      checks: [],
      chapters: [
        {
          documentId: '30',
          chapterIndex: 0,
          title: '能耗口径',
          sectionTitle: '净额',
          baselineRevisionId: '31',
          confirmedRevisionId: '32',
          bindingId: '33',
        },
        {
          documentId: '40',
          chapterIndex: 2,
          title: '月末核对',
          sectionTitle: '依据说明',
          baselineRevisionId: '41',
          confirmedRevisionId: '42',
          bindingId: '43',
        },
      ],
    },
    resolution: {
      ...detail.resolution!,
      canReplayQuestion: true,
      recheckRequestId: 'question-9',
      result: {
        version: 3,
        impact: 'KNOWLEDGE',
        summary: '修订口径',
        checkMethod: '核对原问',
        reference: null,
        regression: null,
        submittedAt: '2026-12-08T10:00:00Z',
        knowledgeBindingId: '33',
      },
    },
  };
  const { dialog, close } = await mount('verify', guided, undefined, 'GOVERNANCE');
  expect(await screen.findByText(statusText)).toBeInTheDocument();
  if (state !== 'RESULT_DELIVERED') {
    // 澄清类状态可填写未通过，仍没有通过复验的选项。
    expect(dialog.getByRole('radio', { name: '通过' })).toBeDisabled();
  }
  fireEvent.click(screen.getByRole('radio', { name: '未通过' }));
  await select('退回环节', '更新知识章节');
  await select('返工章节', '月末核对 · 依据说明');
  fill('复验场景', '按原问题与原计量日期重跑');
  fill('期望结果', '正文应说明计量口径');
  fill('实际结果', '只有月末核对章节缺少说明');
  fill('数据与复验依据', '以实时查询和原始读数对账');
  fireEvent.click(dialog.getByRole('button', { name: '登记复验结论' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/verifications',
    'POST',
    expect.objectContaining({
      decision: 'FAILED',
      returnStep: 'DOCUMENT',
      returnDocumentId: '40',
      returnChapterIndex: 2,
      recheckRequestId: 'question-9',
    }),
    'feedback.verify',
    expect.any(String),
  );
});

/**
 * 已打开的复验窗口应回读待澄清到期，同时保持未交付结果禁止通过。
 */
it('等待澄清到期时无需关闭弹窗即可读到新状态', async () => {
  vi.mocked(api)
    .mockResolvedValueOnce({ state: 'WAITING' })
    .mockResolvedValue({ state: 'WAIT_EXPIRED' });
  const { dialog } = await mount('verify', {
    ...detail,
    resolution: {
      ...detail.resolution!,
      canReplayQuestion: true,
      recheckRequestId: 'replay-waiting',
      result: {
        version: 3,
        impact: 'KNOWLEDGE',
        summary: '按原问复验已确认章节',
        checkMethod: '核对实际返回结果',
        reference: null,
        regression: null,
        submittedAt: detail.issue.updatedAt,
        knowledgeBindingId: '33',
      },
    },
  });
  expect(await dialog.findByText('待澄清')).toBeVisible();
  expect(await dialog.findByText('澄清已到期', {}, { timeout: 6000 })).toBeVisible();
  expect(dialog.getByRole('radio', { name: '通过' })).toBeDisabled();
  expect(dialog.getByRole('radio', { name: '未通过' })).toBeEnabled();
}, 8000);

/**
 * 通过实际下拉操作选择当前字段的选项。
 */
async function select(label: string, value: string) {
  fireEvent.mouseDown(await screen.findByRole('combobox', { name: label }));
  const dropdown = await screen.findByText(value, { selector: '.ant-select-item-option-content' });
  await waitFor(() => expect(dropdown).toBeVisible());
  fireEvent.click(dropdown);
}

/**
 * 使用标签填写实名表单，避免依赖私有 DOM 结构。
 */
function fill(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } });
}

/**
 * 源数据任务固定是否已提交、等待和当前实际结果，便于验证交互切换。
 */
const sourceTask: FeedbackTask = {
  id: 2,
  direction: 'SOURCE_DATA',
  assigneeId: '7',
  assigneeName: '跟进人',
  scope: '样例库存',
  status: 'SUBMITTED',
  canReview: false,
  canAssign: false,
  canChangeStatus: true,
  progress: null,
  resolution: {
    ...detail.resolution!,
    canSaveSourceData: true,
    canReplayQuestion: true,
    result: {
      version: 3,
      impact: 'SOURCE_DATA',
      summary: '调整样例库存数量',
      sourceRepairer: '库存运维组',
      checkMethod: '授权查询显示八箱',
      regression: null,
      reference: null,
      submittedAt: '2026-11-22T10:00:00Z',
    },
  },
};

/**
 * 从完成改回等待时只发跟进字段，显式提醒撤回原待验证结果。
 */
it('源数据任务改回等待同步时只提交跟进', async () => {
  const { dialog, close } = await mount('source', detail, sourceTask);
  expect(dialog.getByLabelText('实际修正人或团队')).toHaveValue('库存运维组');
  fireEvent.click(dialog.getByRole('radio', { name: '等待修正或同步' }));
  await waitFor(() => expect(dialog.getByText('改为跟进会撤回当前待验证结果')).toBeVisible());
  fill('已做工作', '已联系负责人重跑同步');
  fill('下一步安排', '同步后查询目标记录');
  fireEvent.click(dialog.getByRole('button', { name: '保存进展' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/tasks/2/source-progress',
    'POST',
    {
      expectedVersion: 4,
      waitingExternal: true,
      workDone: '已联系负责人重跑同步',
      nextStep: '同步后查询目标记录',
    },
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 已生效路径需要实际修正人、范围和只读结果，工单仍可选。
 */
it('提交源数据修正须确认生效和必要同步', async () => {
  const { dialog, close } = await mount('source', detail, {
    ...sourceTask,
    status: 'IN_PROGRESS',
    waitingExternal: true,
    resolution: { ...sourceTask.resolution, result: null },
  });
  fireEvent.click(dialog.getByRole('radio', { name: '已修正并生效' }));
  await waitFor(() => expect(dialog.getByLabelText('实际修正人或团队')).toBeVisible());
  fill('实际修正人或团队', '库存运维组');
  fill('修正的数据范围与内容', '补齐一条库存记录');
  fill('只读复查方式与实际结果', '查询确认八箱');
  fireEvent.click(dialog.getByRole('button', { name: '提交处理结果' }));
  expect(await dialog.findByText('请确认修正及必要同步已经生效')).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByRole('checkbox', { name: '已确认源系统修正及必要同步已生效' }));
  fireEvent.click(dialog.getByRole('button', { name: '提交处理结果' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/tasks/2/source-results',
    'POST',
    {
      expectedVersion: 4,
      repairer: '库存运维组',
      summary: '补齐一条库存记录',
      checkMethod: '查询确认八箱',
      effectiveConfirmed: true,
    },
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 只有选择原问实测时才关联实际执行编号，人工核对仍以实际案例证据登记。
 */
it.each([false, true])('区分只读人工核对和原问复验 %s', async (replay) => {
  vi.mocked(api)
    .mockResolvedValueOnce({ id: 'source-recheck-1' })
    .mockResolvedValue({ state: 'RESULT_DELIVERED' });
  const { dialog, close } = await mount('verify', detail, sourceTask);
  const submit = dialog.getByRole('button', { name: '登记复验结论' });
  if (replay) {
    // 真实轮次返回前不能登记问数复验。
    await select('复验方式', '用原问题只读复验');
    await waitFor(() => expect(submit).toBeDisabled());
    fireEvent.click(dialog.getByRole('button', { name: '发起只读问数' }));
    expect(await dialog.findByText('已返回结果')).toBeVisible();
    expect(api).toHaveBeenCalledWith('/feedback/issues/8/rechecks?task=2', {
      method: 'POST',
      command: expect.any(String),
    });
  }
  fireEvent.click(screen.getByRole('radio', { name: '通过' }));
  fill('复验场景', '样例商品');
  fill('期望结果', '八箱');
  fill('实际结果', '八箱');
  fill('数据与复验依据', '授权查询对账');
  fireEvent.click(submit);
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/verifications?task=2',
    'POST',
    {
      expectedVersion: 4,
      decision: 'PASSED',
      testScope: '样例商品',
      expected: '八箱',
      actual: '八箱',
      dataBasis: '授权查询对账',
      ...(replay ? { recheckRequestId: 'source-recheck-1' } : {}),
    },
    'feedback.verify',
    expect.any(String),
  );
});

/**
 * 治理结果必须选择可用的正式版本，提交后保留确切绑定。
 */
it('提交知识治理结果时仅可选择可用正式版本', async () => {
  vi.mocked(api).mockResolvedValue({
    items: [
      { id: '61', title: '日末库存口径', revision: 2, availability: 'AVAILABLE' },
      { id: '59', title: '旧日末库存口径', revision: 1, availability: 'PAUSED' },
    ],
  });
  const governance = { ...detail, resolution: { ...detail.resolution!, canSubmitKnowledge: true } };
  const { dialog, close } = await mount('knowledge', governance);
  await select('已发布版本', '日末库存口径 · r2');
  expect(screen.queryByText('旧日末库存口径 · r1')).not.toBeInTheDocument();
  fill('补齐的知识', '补齐商品规格');
  fill('原问题的覆盖依据', '独立对账');
  fireEvent.click(dialog.getByRole('button', { name: '提交治理结果' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/knowledge-results',
    'POST',
    { bindingId: '61', summary: '补齐商品规格', checkMethod: '独立对账', expectedVersion: 4 },
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 实际问数返回之前不能登记结论，网络重试请求保留同一个命令。
 */
it('治理复验关联原问题的实际查询并核对结果', async () => {
  vi.mocked(api)
    .mockRejectedValueOnce(new Error('暂时无法连接'))
    .mockResolvedValueOnce({ id: 'recheck-1' })
    .mockResolvedValue({ state: 'RESULT_DELIVERED' });
  const governance = {
    ...detail,
    resolution: {
      ...detail.resolution!,
      canReplayQuestion: true,
      result: {
        version: 3,
        impact: 'KNOWLEDGE',
        knowledgeBindingId: '61',
        summary: null,
        checkMethod: null,
        reference: null,
        regression: null,
        submittedAt: '2026-11-22T10:00:00Z',
      },
    },
  };
  const { dialog, close } = await mount('verify', governance);
  const start = dialog.getByRole('button', { name: '发起问数' });
  const submit = dialog.getByRole('button', { name: '登记复验结论' });
  expect(submit).toBeDisabled();
  fireEvent.click(start);
  expect(await dialog.findByText('暂时无法连接')).toBeVisible();
  fireEvent.click(start);
  expect(await dialog.findByRole('link', { name: '查看本次回答' })).toHaveAttribute(
    'href',
    '/query?source=1&request=recheck-1',
  );
  await dialog.findByText('已返回结果');
  expect(vi.mocked(api).mock.calls[0][1]).toEqual(vi.mocked(api).mock.calls[1][1]);
  expect(dialog.queryByLabelText('复验场景')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('radio', { name: '通过' }));
  await dialog.findByLabelText('复验场景');
  fill('复验场景', '按原问题复验');
  fill('期望结果', '260 箱');
  fill('实际结果', '260 箱');
  fill('数据与复验依据', '只读库对账');
  fireEvent.click(submit);
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/verifications',
    'POST',
    expect.objectContaining({ decision: 'PASSED', recheckRequestId: 'recheck-1' }),
    'feedback.verify',
    expect.any(String),
  );
});

/**
 * 多轮反馈只传自己的同源前轮编号，不能裸跑追问或用未交付的请求登记通过。
 */
it('重建同源会话后关联真实复验请求', async () => {
  vi.mocked(api)
    .mockResolvedValueOnce({ id: 'recheck-2' })
    .mockResolvedValue({ state: 'RESULT_DELIVERED' });
  const previous = 'eba61bd3-d0fd-4bbb-9507-51482b404307';
  const { dialog, close } = await mount('verify', {
    ...detail,
    resolution: {
      ...detail.resolution!,
      canReplayQuestion: false,
      canRebuildQuestion: true,
      result: {
        version: 3,
        impact: 'KNOWLEDGE',
        knowledgeBindingId: '61',
        summary: '新确认口径',
        checkMethod: null,
        reference: null,
        regression: null,
        submittedAt: '2026-11-22T10:00:00Z',
      },
    },
  });
  const start = dialog.getByRole('button', { name: '接续原追问' });
  expect(start).toBeDisabled();
  expect(dialog.getByRole('link', { name: '重建前文' })).toHaveAttribute('href', '/query?source=1');
  fill('本人前轮问数链接', '/query?source=2&request=' + previous);
  expect(start).toBeDisabled();
  // 来源正确也不能接续缺失或截断的轮次编号。
  fill('本人前轮问数链接', '/query?source=1');
  expect(start).toBeDisabled();
  fill('本人前轮问数链接', '/query?source=1&request=' + previous.slice(1));
  expect(start).toBeDisabled();
  expect(api).not.toHaveBeenCalled();
  fill('本人前轮问数链接', '/query?source=1&request=' + previous);
  fireEvent.click(start);
  await dialog.findByText('已返回结果');
  expect(api).toHaveBeenCalledWith('/feedback/issues/8/rechecks?previousId=' + previous, {
    method: 'POST',
    command: expect.any(String),
  });
  fireEvent.click(screen.getByRole('radio', { name: '通过' }));
  await dialog.findByLabelText('复验场景');
  fill('复验场景', '在同一会话重建门店范围');
  fill('期望结果', '上月销售额');
  fill('实际结果', '与门店汇总一致');
  fill('数据与复验依据', '同源授权下的实际问数与门店报表');
  fireEvent.click(dialog.getByRole('button', { name: '登记复验结论' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/verifications',
    'POST',
    expect.objectContaining({ decision: 'PASSED', recheckRequestId: 'recheck-2' }),
    'feedback.verify',
    expect.any(String),
  );
});

/**
 * 结果只有确认生效后才会开始待验证流程。
 */
it('提交展示修复前要求生效确认', async () => {
  const { dialog, close } = await mount('result');
  expect(dialog.getByRole('radio', { name: '排查跟进' })).toBeChecked();
  fireEvent.click(dialog.getByRole('radio', { name: '已修复并生效' }));
  await select('修复影响范围', '展示与表述');
  fill('修正说明', '合并重复的单值结果');
  fill('复查方式与结果', '回看同一答案只显示一句');
  fireEvent.click(dialog.getByRole('button', { name: '提交处理结果' }));
  expect(await dialog.findByText('请确认修复已生效')).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByRole('checkbox', { name: '已确认本次修复生效' }));
  fireEvent.click(dialog.getByRole('button', { name: '提交处理结果' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/results',
    'POST',
    expect.objectContaining({
      impact: 'DISPLAY',
      effectiveConfirmed: true,
      expectedVersion: 4,
    }),
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 技术跟进的两个阶段都提交实际进展，并按当前选择决定是否等待生效。
 */
it.each([
  ['等待修复生效', true],
  ['排查跟进', false],
])('技术任务处于%s时只提交跟进记录', async (stage, waitingExternal) => {
  const { dialog, close } = await mount('result');
  fireEvent.click(dialog.getByRole('radio', { name: stage }));
  await waitFor(() => expect(dialog.queryByLabelText('修复影响范围')).not.toBeInTheDocument());
  fill('已做工作', '已完成变更，等待发布');
  fill('下一步安排', '部署后回看原问题');
  fireEvent.click(dialog.getByRole('button', { name: '保存进展' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/technical-progress',
    'POST',
    {
      expectedVersion: 4,
      waitingExternal,
      workDone: '已完成变更，等待发布',
      nextStep: '部署后回看原问题',
    },
    'feedback.process',
    expect.any(String),
  );
});

/**
 * 涉及查询安全必须记录复测，回包不明时只重用本次提交。
 */
it('安全修复要求回归记录，重试复用同一命令', async () => {
  vi.mocked(mutation).mockRejectedValueOnce(new Error('暂时无法核实提交结果'));
  const { dialog, close } = await mount('result');
  fireEvent.click(dialog.getByRole('radio', { name: '已修复并生效' }));
  await select('修复影响范围', '查询与安全');
  fill('修正说明', '核查当前筛选');
  fill('复查方式与结果', '原问题从受控页面复查');
  await screen.findByLabelText('相关场景测试结果');
  fill('相关场景测试结果', '撤权回放已阻断');
  fireEvent.click(dialog.getByRole('checkbox', { name: '已确认本次修复生效' }));
  fireEvent.click(dialog.getByRole('button', { name: '提交处理结果' }));
  expect(await dialog.findByText('请确认相关场景测试已通过')).toBeVisible();
  fireEvent.click(dialog.getByRole('checkbox', { name: '已核对原问题和受限场景，测试均通过' }));
  fireEvent.click(dialog.getByRole('button', { name: '提交处理结果' }));
  expect(await dialog.findByText('暂时无法核实提交结果')).toBeVisible();
  fireEvent.click(dialog.getByRole('button', { name: '核对并重试' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0]).toEqual(vi.mocked(mutation).mock.calls[1]);
  expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
    regressionPassed: true,
    regression: '撤权回放已阻断',
  });
});

/**
 * 人工复验字段和实际失败结论会被真实提交，旧版本保留草稿。
 */
it('复验冲突后保留失败结论并重新核对版本', async () => {
  vi.mocked(mutation).mockRejectedValueOnce(new ApiError(409001, '已变化'));
  const { dialog, refresh, close } = await mount('verify');
  refresh.mockResolvedValueOnce(undefined).mockResolvedValueOnce({ ...detail, version: 6 });
  fireEvent.click(screen.getByRole('radio', { name: '未通过' }));
  fill('复验场景', '回看原问题');
  fill('期望结果', '只出现一次');
  fill('实际结果', '出现两次');
  fill('数据与复验依据', '当次展示记录');
  fireEvent.click(dialog.getByRole('button', { name: '登记人工复验' }));
  expect(await dialog.findByText('事项已更新')).toBeVisible();
  fireEvent.click(dialog.getByRole('button', { name: '读取最新版本' }));
  expect(await dialog.findByText('暂时无法读取当前事项')).toBeVisible();
  fireEvent.click(dialog.getByRole('button', { name: '读取最新版本' }));
  await waitFor(() => expect(dialog.getByRole('button', { name: '登记人工复验' })).toBeEnabled());
  expect(dialog.getByLabelText('实际结果')).toHaveValue('出现两次');
  fireEvent.click(dialog.getByRole('button', { name: '登记人工复验' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    '/feedback/issues/8/verifications',
    'POST',
    expect.objectContaining({ decision: 'FAILED', expectedVersion: 6 }),
    'feedback.verify',
    expect.any(String),
  );
});

/**
 * 结案前只读预览，返回修改保留草稿，只有确认后才提交原提问人。
 */
it('核对回告模板与原提问人后提交结案', async () => {
  const { dialog, close } = await mount('resolve');
  fill('结案结论', '内部核查说明');
  fill('结案依据', '现场复验记录');
  fireEvent.click(dialog.getByRole('button', { name: '核对结案与回告' }));
  const confirmation = await dialog.findByRole('button', { name: '结案并确认回告' });
  await waitFor(() => expect(confirmation).toHaveFocus());
  expect(dialog.getByText('原提问用户')).toBeVisible();
  expect(dialog.getByText(preview.message)).toBeVisible();
  expect(api).toHaveBeenCalledWith('/feedback/issues/8/closure-preview?outcome=RESOLVED');
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByRole('button', { name: '返回修改' }));
  expect(dialog.getByLabelText('结案依据')).toHaveValue('现场复验记录');
  fireEvent.click(dialog.getByRole('button', { name: '核对结案与回告' }));
  fireEvent.click(await dialog.findByRole('button', { name: '结案并确认回告' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/closures',
    'POST',
    expect.objectContaining({
      recipientId: '9',
      confirmedTemplate: 'RESOLVED_ASK',
      outcome: 'RESOLVED',
      expectedVersion: 4,
    }),
    'feedback.close',
    expect.any(String),
  );
});

/**
 * 已通过的原问复验提供真实结案依据，可以直接确认回告。
 */
it('用有效复验内容直接核对回告', async () => {
  const issue: IssueDetail = {
    ...detail,
    knowledgeWorkflow: {
      route: 'GOVERNANCE',
      currentStep: 'CLOSE',
      scopeVersion: 2,
      canWork: true,
      canAssign: false,
      canReview: true,
      steps: [],
      checks: [],
    },
    resolution: {
      ...detail.resolution!,
      verification: {
        version: 4,
        decision: 'PASSED',
        valid: true,
        testScope: '原问题',
        expected: '库存口径正确',
        actual: '当前已发布口径匹配原问题',
        dataBasis: '原问复验及只读对账',
        verifiedAt: detail.issue.updatedAt,
      },
    },
  };
  const { dialog, close } = await mount('resolve', issue);
  const confirm = await dialog.findByRole('button', { name: '结案并确认回告' });
  expect(dialog.getByText('原问复验及只读对账', { selector: 'span' })).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(confirm);
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenCalledWith(
    '/feedback/issues/8/closures',
    'POST',
    expect.objectContaining({
      conclusion: '当前已发布口径匹配原问题',
      basis: '原问复验及只读对账',
    }),
    'feedback.close',
    expect.any(String),
  );
});

/**
 * 其他结案明确原因，取消或预览失败均不写入。
 */
it('说明结案保留真实原因并允许预览重试', async () => {
  vi.mocked(api)
    .mockRejectedValueOnce(new Error('预览暂不可用'))
    .mockResolvedValue({
      ...preview,
      template: 'NOT_REPRODUCED',
      message: '本次核查未能复现问题。',
    });
  const { dialog, close } = await mount('explain');
  await select('结案原因', '未复现');
  fill('结案结论', '当前条件未复现');
  fill('结案依据', '核对实际页面');
  fireEvent.click(dialog.getByRole('button', { name: '核对结案与回告' }));
  expect(await dialog.findByText('预览暂不可用')).toBeVisible();
  fireEvent.click(dialog.getByRole('button', { name: '核对结案与回告' }));
  expect(await dialog.findByText('本次核查未能复现问题。')).toBeVisible();
  expect(api).toHaveBeenLastCalledWith(
    '/feedback/issues/8/closure-preview?outcome=CLOSED_OTHER&reason=NOT_REPRODUCED',
  );
  fireEvent.click(dialog.getByRole('button', { name: '返回修改' }));
  fireEvent.click(dialog.getByRole('button', { name: /取\s*消/ }));
  expect(close).toHaveBeenCalledOnce();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 权限撤回与 403 都需要一次事实重读。
 */
it('复验被拒绝时重读资格', async () => {
  vi.mocked(mutation).mockRejectedValueOnce(new ApiError(403003, '当前无复验资格'));
  const { dialog, refresh, close } = await mount('verify');
  fireEvent.click(screen.getByRole('radio', { name: '通过' }));
  fill('复验场景', '原问');
  fill('期望结果', '一句');
  fill('实际结果', '一句');
  fill('数据与复验依据', '现行界面');
  fireEvent.click(dialog.getByRole('button', { name: '登记人工复验' }));
  expect(await dialog.findByText('当前无复验资格')).toBeVisible();
  expect(refresh).toHaveBeenCalledOnce();
  expect(close).not.toHaveBeenCalled();
});

/**
 * 预览返回的新版本不能直接确认，清除旧资格时按钮立即关闭。
 */
it('预览版本变化要求重新读取后才能确认', async () => {
  vi.mocked(api).mockResolvedValueOnce({ ...preview, version: 5 });
  const { dialog, refresh } = await mount('resolve');
  fill('结案结论', '已验证');
  fill('结案依据', '复验记录');
  fireEvent.click(dialog.getByRole('button', { name: '核对结案与回告' }));
  expect(await dialog.findByText('事项已更新')).toBeVisible();
  expect(dialog.getByRole('button', { name: '核对结案与回告' })).toBeDisabled();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByRole('button', { name: /取\s*消/ }));
  expect(refresh).not.toHaveBeenCalled();
});

/**
 * 撤权发生在弹窗已打开时也不提供继续提交。
 */
it('当前失去结案资格时暂停提交', async () => {
  const { dialog } = await mount('resolve', {
    ...detail,
    resolution: { ...detail.resolution!, canResolve: false },
  });
  expect(dialog.getByText('当前事项已无法执行此操作')).toBeVisible();
  expect(dialog.getByRole('button', { name: '核对结案与回告' })).toBeDisabled();
  expect(api).not.toHaveBeenCalled();
});
