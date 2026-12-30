import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { renderPage } from '../../helpers/renderPage';
import {
  type ValidationDetail,
  type ValidationQuestion,
  type ValidationRun,
  ValidationQuestionDialog,
  ValidationReport,
  ValidationSummary,
} from '../../../src/modules/knowledge/ReleaseValidationPanel';

/** 验证运行固定一个候选，旧成绩不能办理新一轮裁定。 */
const run: ValidationRun = {
  id: 'run',
  candidateId: '10',
  buildId: 'build',
  state: 'AGENT_RUNNING',
  createdAt: '2026-12-29T02:30:00Z',
};

/** 固定规则已通过的题仍需单独观察真实问数。 */
const original: ValidationQuestion = {
  id: '1',
  testId: '2',
  testRevisionId: '3',
  revision: 1,
  mode: 'EXPLANATION',
  question: '数量按什么单位记录',
  expected: '请补充单位',
  basis: '核对单位',
  actualCount: null,
  statement: null,
  failureCode: null,
  executorId: '8',
  evidence: [],
  state: 'PASSED',
  judgment: null,
  expectedAction: 'WAITING',
  queryState: 'PASSED',
  queryOutcome: 'WAITING',
};

/** 包括已交付、问数失败、执行中和只有固定规则的旧题。 */
const detail: ValidationDetail = {
  run,
  history: [run],
  canReadResults: true,
  canReadEvidence: false,
  questions: [
    original,
    { ...original, id: '2', queryState: 'FAILED', queryOutcome: 'WRONG_BINDING' },
    { ...original, id: '3', queryState: 'PENDING', queryOutcome: null },
    { ...original, id: '4', state: 'PENDING_JUDGMENT', queryState: null, queryOutcome: null },
  ],
};

/**
 * 验证尚未完成时不得提前显示可裁定，也不能把固定对账通过误算为实际通过。
 */
it('汇总与逐题列使用同一份问数状态，运行中只读', () => {
  const open = vi.fn();
  renderPage(
    <>
      <ValidationSummary data={detail} />
      <ValidationReport data={detail} activeRun={run.id} open={open} select={vi.fn()} canJudge />
    </>,
    '/releases',
    ['releases.view'],
  );
  const summary = within(screen.getByLabelText('验证结果汇总'));
  expect(summary.getByText('问数验证中')).toBeVisible();
  expect(summary.getByText('通过 1')).toBeVisible();
  expect(summary.getByText('未通过 1')).toBeVisible();
  expect(summary.getByText('待裁定 1')).toBeVisible();
  expect(screen.getByRole('columnheader', { name: '真实问数' })).toBeVisible();
  expect(screen.getByText('验证中')).toBeVisible();
  expect(screen.queryByText('办理裁定')).toBeNull();
  fireEvent.click(screen.getAllByRole('button', { name: '查看结果' })[0]);
  expect(open).toHaveBeenCalledWith(expect.objectContaining({ id: '4' }), false);
});

/**
 * 不能借汇总和旧记录绕过逐题查看权限。
 */
it('撤销权限后隐藏逐题内容及统计', () => {
  const hidden = { ...detail, canReadResults: false, history: [run, { ...run, id: 'old' }] };
  renderPage(
    <>
      <ValidationSummary data={hidden} />
      <ValidationReport data={hidden} activeRun="other" open={vi.fn()} select={vi.fn()} canJudge />
    </>,
    '/releases',
    ['releases.view'],
  );
  expect(screen.getByText('当前账号无法查看此来源的逐题结果和证据')).toBeVisible();
  expect(screen.queryByText(original.question)).toBeNull();
  expect(screen.queryByLabelText('验证结果汇总')).toBeNull();
});

/**
 * 详情只显示可披露的状态和对账原因，未知内部值不透传。
 */
it.each([
  ['PASSED', 'WAITING', '问数通过', '追问澄清，未派发业务 SQL'],
  ['FAILED', 'WRONG_BINDING', '问数未通过', '问数预期追问澄清，实际版本不符'],
  ['FAILED', 'private-failure', '问数未通过', '问数预期追问澄清，实际未取得有效回执'],
  ['PENDING', null, '问数验证中', null],
] as const)('回看问数 %s %s', async (queryState, queryOutcome, label, message) => {
  renderPage(
    <ValidationQuestionDialog
      row={{ ...original, queryState, queryOutcome }}
      run={run}
      path="/releases/1"
      version={1}
      judge={false}
      canReadEvidence={false}
      close={vi.fn()}
      refresh={async () => undefined}
    />,
    '/releases',
    ['releases.view'],
  );
  const dialog = within(await screen.findByRole('dialog'));
  expect(dialog.getByText('固定规则结果')).toBeInTheDocument();
  await waitFor(() => expect(dialog.getByText(label)).toBeVisible());
  if (message) expect(dialog.getByText(message)).toBeVisible();
  expect(dialog.queryByText(/private-failure/)).toBeNull();
});

/**
 * 未提交的裁定内容应有独立确认，默认焦点保留编辑输入。
 */
it('取消人工裁定可以继续填写，只有明确放弃才关闭', async () => {
  const close = vi.fn();
  renderPage(
    <ValidationQuestionDialog
      row={{ ...original, state: 'PENDING_JUDGMENT' }}
      run={{ ...run, state: 'AWAITING_JUDGMENT' }}
      path="/releases/1"
      version={3}
      judge
      canReadEvidence
      close={close}
      refresh={async () => undefined}
    />,
    '/',
    ['releases.view', 'knowledge.view', 'test-cases.judge'],
  );
  const input = await screen.findByLabelText('裁定依据');
  fireEvent.change(input, { target: { value: '按台账逐日对比' } });
  fireEvent.click(screen.getByRole('button', { name: '取消' }));
  const keep = await screen.findByRole('button', { name: '继续裁定' });
  expect(keep.closest('[role="dialog"]')).toHaveClass('app-confirm-dialog');
  await waitFor(() => expect(keep).toHaveFocus());
  fireEvent.click(keep);
  await waitFor(() => expect(keep).not.toBeInTheDocument());
  expect(input).toHaveValue('按台账逐日对比');
  expect(close).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '取消' }));
  fireEvent.click(await screen.findByRole('button', { name: '放弃修改' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
});
