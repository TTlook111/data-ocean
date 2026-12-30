import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import {
  KnowledgeWithdrawalDialog,
  KnowledgeWithdrawalHistory,
} from '../../../src/modules/knowledge/KnowledgeWithdrawal';
import { BatchRollbackDialog } from '../../../src/modules/knowledge/KnowledgeBatchActions';
import { PublishReleaseDialog } from '../../../src/modules/knowledge/ReleasePublicationPanel';
import {
  VersionControlActions,
  VersionPauseSummary,
  VersionRecoverySummary,
  type VersionUse,
} from '../../../src/modules/knowledge/VersionUseControls';

/**
 * 保留弹窗、路由、权限与写入核实流程，只隔离服务。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

// 测试只使用独立的文档版本和暂停记录。
const path = '/knowledge/sources/1/bindings/24';
const pause = {
  id: '5',
  reason: '指标范围待核对',
  pausedAt: '2026-10-10T08:00:00Z',
  restoredAt: null,
  restoreReason: null,
  runId: 'run',
  runBindingId: '24',
};
const paused: VersionUse = {
  active: pause,
  history: [pause],
  recovery: { state: 'UNVERIFIED', runId: null, issue: null, canRun: true },
};

/**
 * 各用例使用独立的命令和接口回执。
 */
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});

/**
 * 只开放恢复测试与题目查看权，验证通过前不开放解除暂停。
 */
it('启动恢复验证只打开本次运行，不直接恢复知识', async () => {
  const openRun = vi.fn();
  vi.mocked(mutation).mockResolvedValue({ targetId: 'run-2' });
  renderPage(
    <>
      <VersionPauseSummary title="站点读数" data={paused} />
      <VersionRecoverySummary data={paused} bindingId="24" openRun={openRun} />
      <VersionControlActions title="站点读数" path={path} data={paused} available openRun={openRun}>
        {null}
      </VersionControlActions>
    </>,
    '/',
    ['releases.test', 'test-cases.view', 'governance.allow'],
  );
  expect(screen.getByLabelText('暂停范围与原因')).toHaveTextContent('指标范围待核对');
  expect(screen.queryByRole('button', { name: '确认恢复' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '运行恢复验证' }));
  await waitFor(() => expect(openRun).toHaveBeenCalledWith('run-2'));
  expect(mutation).toHaveBeenCalledTimes(1);
  expect(mutation).toHaveBeenCalledWith(
    path + '/pauses/5/runs',
    'POST',
    {},
    'releases.test',
    expect.any(String),
  );
});

/**
 * 通过的运行只对相应暂停有效，显式恢复要再次提交证据。
 */
it('确认恢复绑定已核对的运行并校验非空依据', async () => {
  const openRun = vi.fn();
  const data: VersionUse = {
    ...paused,
    recovery: { state: 'RECOVERY_PASSED', runId: 'run', issue: null, canRun: true },
  };
  vi.mocked(mutation).mockResolvedValue({ targetId: '5' });
  renderPage(
    <>
      <VersionRecoverySummary data={data} bindingId="24" openRun={openRun} />
      <VersionControlActions title="站点读数" path={path} data={data} available openRun={openRun}>
        {null}
      </VersionControlActions>
    </>,
    '/',
    ['test-cases.view', 'governance.allow'],
  );
  fireEvent.click(screen.getByText('查看验证记录'));
  expect(openRun).toHaveBeenCalledWith('run');
  fireEvent.click(screen.getByRole('button', { name: '确认恢复' }));
  const dialog = within(await screen.findByRole('dialog', { name: '核对并恢复知识' }));
  fireEvent.click(dialog.getByRole('button', { name: '确认恢复' }));
  await dialog.findByText('请填写风险已消除的依据');
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.change(dialog.getByLabelText('风险已消除的依据'), {
    target: { value: '  已逐项复核  ' },
  });
  fireEvent.click(dialog.getByRole('button', { name: '确认恢复' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      path + '/pauses/5/restore',
      'POST',
      { reason: '已逐项复核', runId: 'run' },
      'governance.allow',
      expect.any(String),
    ),
  );
});

/**
 * 危险操作必须可取消，关闭有输入的暂停窗时焦点留在安全选项。
 */
it('放弃暂停说明先确认，继续填写不会误提交', async () => {
  vi.mocked(mutation).mockResolvedValue({ targetId: '6' });
  renderPage(
    <VersionControlActions
      title="站点读数"
      path={path}
      data={{ active: null, recovery: null, history: [] }}
      available
      openRun={vi.fn()}
    >
      {null}
    </VersionControlActions>,
    '/',
    ['versions.pause'],
  );
  fireEvent.click(screen.getByText('更多'));
  fireEvent.click(await screen.findByText('暂停知识'));
  const dialog = within(await screen.findByRole('dialog', { name: '暂停知识' }));
  const reason = dialog.getByLabelText('暂停原因');
  fireEvent.change(reason, { target: { value: '等待复核' } });
  fireEvent.click(dialog.getByRole('button', { name: '取消' }));
  const keep = await screen.findByRole('button', { name: '继续填写' });
  const warning = keep.closest<HTMLElement>('[role="dialog"]')!;
  expect(warning).toHaveClass('app-confirm-dialog');
  expect(warning).toHaveTextContent('放弃已填写的说明？');
  await waitFor(() => expect(keep).toHaveFocus());
  fireEvent.click(keep);
  await waitFor(() => expect(warning).not.toBeInTheDocument());
  expect(reason).toHaveValue('等待复核');
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByRole('button', { name: '确认暂停' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      path + '/pauses',
      'POST',
      { reason: '等待复核', runId: undefined },
      'versions.pause',
      expect.any(String),
    ),
  );
});

/**
 * 旧撤下范围过期后保留原因，必须重新看到新引用方才能提交。
 */
it('撤下冲突后刷新完整范围，保留填写内容并更换核对凭据', async () => {
  const close = vi.fn();
  const initial = [{ bindingId: '24', title: '站点读数', revision: 3, depth: 0 }];
  const changed = [
    ...initial,
    { bindingId: '25', title: '日汇总', revision: 2, depth: 1 },
    { bindingId: '26', title: '趋势', revision: 1, depth: 2 },
  ];
  vi.mocked(api)
    .mockResolvedValueOnce({ members: initial, reviewToken: 'old' })
    .mockResolvedValue({ members: changed, reviewToken: 'new' });
  vi.mocked(mutation)
    .mockRejectedValueOnce(new ApiError(409002, '依赖范围已改变'))
    .mockResolvedValueOnce({ targetId: '27' });
  renderPage(<KnowledgeWithdrawalDialog path={path} close={close} />, '/', ['releases.withdraw']);
  await screen.findByText('撤下目标');
  const reason = screen.getByLabelText('撤下原因');
  fireEvent.change(reason, { target: { value: '需重新确认' } });
  const submit = screen.getByRole('button', { name: '确认撤下' });
  fireEvent.click(submit);
  const retry = await screen.findByRole('button', { name: '重新核对范围' });
  expect(submit).toBeDisabled();
  fireEvent.click(retry);
  await screen.findByText('间接引用方');
  expect(screen.getByText('直接引用方')).toBeInTheDocument();
  expect(reason).toHaveValue('需重新确认');
  fireEvent.click(submit);
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(mutation).toHaveBeenLastCalledWith(
    path + '/withdrawals',
    'POST',
    { reason: '需重新确认', reviewToken: 'new' },
    'releases.withdraw',
    expect.any(String),
  );
  expect(vi.mocked(mutation).mock.calls[1][4]).not.toBe(vi.mocked(mutation).mock.calls[0][4]);
});

/**
 * 历史回看不应提供第二次撤下的操作。
 */
it('按正式绑定读取历史，不向只读入口提供撤下按钮', async () => {
  vi.mocked(api).mockResolvedValue({
    at: pause.pausedAt,
    reason: '资料变更',
    members: [{ bindingId: '24', title: '站点读数', revision: 3, depth: 0 }],
  });
  renderPage(<KnowledgeWithdrawalHistory path={path} />, '/', ['knowledge.view']);
  await screen.findByText('资料变更');
  expect(api).toHaveBeenCalledWith(path + '/withdrawals');
  expect(screen.queryByRole('button', { name: '确认撤下' })).toBeNull();
});

/**
 * 回退有一个失效成员就必须整批阻断。
 */
it('上一版失效时保留阻断原因且不允许部分回退', async () => {
  vi.mocked(api).mockResolvedValue({
    reviewToken: null,
    rows: [
      {
        taskId: '41',
        title: '站点读数',
        currentRevision: 2,
        targetRevision: null,
        issue: '没有直接上一版',
        paused: true,
      },
    ],
  });
  renderPage(<BatchRollbackDialog source="1" id="22" close={vi.fn()} />, '/', [
    'versions.rollback',
  ]);
  await screen.findByText('没有直接上一版');
  expect(screen.getByRole('button', { name: '确认整批回退' })).toBeDisabled();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 预检返回不完整清单时，不能仅凭核对号开放危险操作。
 */
it.each(['撤下', '回退'])('缺少实际成员时不能确认%s', async (mode) => {
  vi.mocked(api).mockResolvedValue({ members: [], rows: [], reviewToken: 'partial' });
  renderPage(
    mode === '撤下' ? (
      <KnowledgeWithdrawalDialog path={path} close={vi.fn()} />
    ) : (
      <BatchRollbackDialog source="1" id="22" close={vi.fn()} />
    ),
    '/',
    ['releases.withdraw', 'versions.rollback'],
  );
  await screen.findByText(mode + '范围不完整，请重新加载');
  const name = mode === '撤下' ? '确认撤下' : '确认整批回退';
  expect(screen.getByRole('button', { name })).toBeDisabled();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 用户确认仅针对当前版本的发布预检，检查失败不得提交。
 */
it.each([true, false])('按完整预检决定是否发布（通过 %s）', async (ready) => {
  const release = '/knowledge/sources/1/releases/41';
  const close = vi.fn();
  const refresh = vi.fn(async () => undefined);
  if (ready) {
    vi.mocked(api).mockResolvedValue({
      reviewToken: 'reviewed',
      title: '监测记录',
      targetRevision: 2,
      beforeRevision: 1,
      candidateId: '7',
      verifiedChunks: 2,
    });
  } else {
    vi.mocked(api).mockRejectedValue(new ApiError(409301, '索引已失效'));
  }
  vi.mocked(mutation).mockResolvedValue({ targetId: '43' });
  renderPage(
    <PublishReleaseDialog
      source="1"
      id="41"
      path={release}
      version={3}
      ready
      close={close}
      refresh={refresh}
    />,
    '/',
    ['releases.publish'],
  );
  const submit = screen.getByRole('button', { name: '确认发布' });
  if (ready) {
    // 生产请求只引用明确核对过的版本。
    await screen.findByText('全部通过 · 2 个片段已核实');
    fireEvent.click(submit);
    await waitFor(() => expect(close).toHaveBeenCalledOnce());
    expect(refresh).toHaveBeenCalledOnce();
    expect(mutation).toHaveBeenCalledWith(
      release + '/publish',
      'POST',
      { expectedVersion: 3, reviewToken: 'reviewed' },
      'releases.publish',
      expect.any(String),
    );
  } else {
    await screen.findByText('发布检查未通过');
    expect(submit).toBeDisabled();
    expect(mutation).not.toHaveBeenCalled();
  }
});

/**
 * 明确的回退回执到达前，只能核实已提交的批次，不能再次切换指针。
 */
it('回退后核实原批次并回看上一版', async () => {
  const url = '/knowledge/sources/1/publication-batches/22';
  const row = {
    taskId: '41',
    title: '归档',
    currentBindingId: '24',
    currentRevision: 2,
    targetBindingId: '21',
    targetRevision: 1,
    issue: null,
    paused: true,
  };
  let verified = false;
  vi.mocked(api).mockImplementation(async (endpoint) => {
    if (endpoint === url + '/rollback-preview') return { rows: [row], reviewToken: 'scope' };
    if (endpoint !== url) throw new Error('回读了其他批次');
    return {
      id: '22',
      status: verified ? 'ROLLED_BACK' : 'ROLLBACK_RECONCILE',
      rows: [
        {
          ...row,
          currentBindingId: '21',
          currentRevision: 1,
          publishedBindingId: '24',
          publishedRevision: 2,
        },
      ],
      rollback: {
        actor: '1',
        reason: '范围不符',
        at: pause.pausedAt,
        verifiedAt: verified ? pause.pausedAt : null,
      },
    };
  });
  vi.mocked(mutation).mockImplementation(async (endpoint) => {
    if (endpoint === url + '/rollback-reconciliations') verified = true;
    return { targetId: '50' };
  });
  renderPage(<BatchRollbackDialog source="1" id="22" close={vi.fn()} />, '/', [
    'versions.rollback',
  ]);
  await screen.findByText('归档');
  fireEvent.change(screen.getByLabelText('回退原因'), { target: { value: '  范围不符  ' } });
  fireEvent.click(screen.getByRole('button', { name: '确认整批回退' }));
  await screen.findByText('回退结果待核实');
  expect(mutation).toHaveBeenCalledWith(
    url + '/rollback',
    'POST',
    { reason: '范围不符', reviewToken: 'scope' },
    'versions.rollback',
    expect.any(String),
  );
  expect(screen.queryByRole('button', { name: '确认整批回退' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '核实实际结果' }));
  await screen.findByText('已回退');
  expect(mutation).toHaveBeenLastCalledWith(
    url + '/rollback-reconciliations',
    'POST',
    {},
    'versions.rollback',
    expect.any(String),
  );
  expect(mutation).toHaveBeenCalledTimes(2);
  expect(screen.getByLabelText('实际回退记录')).toHaveTextContent('范围不符');
});

/**
 * 索引暂时无法核实时可以重新预检，不能直接跳过核对或自动提交。
 */
it('留在发布弹窗内重新核对索引，成功后仍等待明确确认', async () => {
  const path = '/knowledge/sources/1/releases/41';
  vi.mocked(api)
    .mockRejectedValueOnce(new ApiError(409302, '暂未核实索引代次与本批完整内容一致'))
    .mockResolvedValueOnce({
      reviewToken: 'current',
      title: '场站',
      targetRevision: 1,
      beforeRevision: null,
      verifiedChunks: 2,
      candidateId: '7',
      buildId: 'index',
      runId: 'run',
    });
  renderPage(
    <PublishReleaseDialog
      source="1"
      id="41"
      path={path}
      version={4}
      ready
      close={vi.fn()}
      refresh={async () => undefined}
    />,
    '/',
    ['releases.publish'],
  );
  const submit = screen.getByRole('button', { name: '确认发布' });
  const retry = await screen.findByRole('button', { name: '重新核对' });
  expect(submit).toBeDisabled();
  fireEvent.click(retry);
  await screen.findByText('全部通过 · 2 个片段已核实');
  expect(submit).toBeEnabled();
  expect(api).toHaveBeenCalledTimes(2);
  expect(api).toHaveBeenLastCalledWith(path + '/impact-preview', {
    method: 'POST',
    body: { action: 'PUBLISH', expectedVersion: 4 },
  });
  expect(mutation).not.toHaveBeenCalled();
});

/** 未收到回执再进入时回显该次写入原因，不能改字或发起第二次提交。 */
it.each(['撤下', '暂停'])('恢复%s窗口时锁定原原因并仅核实原命令', async (mode) => {
  const withdraw = mode === '撤下';
  const permission = withdraw ? 'releases.withdraw' : 'versions.pause';
  const mount = () =>
    renderPage(
      withdraw ? (
        <KnowledgeWithdrawalDialog path={path} close={vi.fn()} />
      ) : (
        <VersionControlActions
          title="站点读数"
          path={path}
          data={{ active: null, recovery: null, history: [] }}
          available
          openRun={vi.fn()}
        >
          {null}
        </VersionControlActions>
      ),
      '/',
      [permission],
    );
  const show = async () => {
    if (!withdraw) {
      fireEvent.click(screen.getByText('更多'));
      fireEvent.click(await screen.findByText('暂停知识'));
    } else await screen.findByText('撤下目标');
    return screen.findByLabelText(mode + '原因');
  };
  const receipts = vi.fn().mockResolvedValue({ state: 'COMMITTED', target: { id: '27' } });
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/commands/')) return receipts(url);
    return {
      members: [{ bindingId: '24', title: '站点读数', revision: 3, depth: 0 }],
      reviewToken: 'reviewed',
    };
  });
  vi.mocked(mutation).mockRejectedValueOnce(new Error('等待核实'));
  const first = mount();
  fireEvent.change(await show(), { target: { value: ' 核查引用 ' } });
  if (withdraw) {
    fireEvent.click(screen.getByRole('button', { name: '取消' }));
    fireEvent.click(await screen.findByText('继续填写'));
  }
  fireEvent.click(screen.getByRole('button', { name: '确认' + mode }));
  await screen.findByText('核实原提交');
  first.unmount();
  mount();
  const original = await show();
  expect(original).toBeDisabled();
  expect(original).toHaveValue('核查引用');
  fireEvent.click(await screen.findByText('核实原提交'));
  await waitFor(() => expect(receipts).toHaveBeenCalledOnce());
  expect(receipts.mock.calls[0][0]).toContain(vi.mocked(mutation).mock.calls[0][4]);
  expect(mutation).toHaveBeenCalledOnce();
});
