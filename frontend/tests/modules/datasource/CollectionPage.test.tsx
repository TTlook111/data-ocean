import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { CollectionPage } from '../../../src/modules/datasource/CollectionPage';
import { api, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';

/**
 * 保留真实交互与提交逻辑，只替换读写接口。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 隔离真实进度连接，恢复其他页面使用的浏览器环境。
 */
afterEach(() => vi.unstubAllGlobals());

/**
 * 两次核对分别中断在读版本和读影响，只有第三次的版本与凭据能用于提交。
 */
it('取消采集失败后保留原因并重新核对最新任务', async () => {
  let notify: (() => void) | undefined;
  const disconnected = vi.fn();
  vi.stubGlobal(
    'EventSource',
    class {
      /**
       * 模拟取消输入仍打开时进度推送触发的后台核权。
       */
      addEventListener(name: string, handle: () => void) {
        if (name === 'collection.progress') notify = handle;
      }
      /**
       * 卸载时结束模拟订阅。
       */
      close() {
        disconnected();
      }
    },
  );
  const task = {
    taskId: '6',
    taskNo: 'COL-006',
    sourceId: '1',
    state: 'QUEUED',
    version: 7,
    triggerKind: 'MANUAL',
    actor: { id: '1', name: '操作员' },
    scopeLabel: '全部对象',
  };
  const path = '/collection-tasks/6';
  let step = 0;
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/datasources/options')) {
      // 当前有权读取的唯一来源。
      return [{ id: '1', name: '测试来源', version: 1, type: 'MYSQL' }];
    }
    if (url === path) {
      // 首次详情和故障恢复后均按当前任务读回。
      if (step === 1) throw new Error('读取最新任务失败');
      return { ...task, version: task.version + step };
    }
    if (url === path + '/impact-preview') {
      // 预览失败不得进入提交。
      if (step === 2) throw new Error('取消影响预览失败');
      return { affected: [], changes: [], warnings: [], reviewToken: 'latest' };
    }
    return { items: [task], total: 1, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockResolvedValue({ taskId: '6' });
  renderPage(<CollectionPage />, '/collections?source=1&task=6', [
    'collections.view',
    'collections.cancel',
  ]);
  fireEvent.click(await screen.findByRole('button', { name: '取消采集' }));
  const dialog = within(
    (await screen.findByLabelText('取消原因')).closest<HTMLElement>('[role=dialog]')!,
  );
  const reason = '改在低峰时段';
  fireEvent.change(dialog.getByLabelText('取消原因'), { target: { value: reason } });
  for (const error of ['读取最新任务失败', '取消影响预览失败']) {
    // 失败仍停留在原弹窗，任务不变且没有提交。
    step++;
    if (step === 1) {
      // 先确认后台读取也已失败，再手动重试，避免依赖一秒轮询是否恰好执行。
      notify?.();
      await waitFor(() => expect(disconnected).toHaveBeenCalled());
    }
    fireEvent.click(dialog.getByRole('button', { name: '核对' }));
    // 嵌套弹窗的节点可能先于可见状态挂载，等到用户确实能看到错误才继续核对。
    await waitFor(() => expect(dialog.getByText(error)).toBeVisible());
    expect(dialog.getByLabelText('取消原因')).toHaveValue(reason);
    expect(mutation).not.toHaveBeenCalled();
  }
  step++;
  const confirm = dialog.getByRole('button', { name: '核对' });
  fireEvent.click(confirm);
  await screen.findByRole('button', { name: '确认取消采集' });
  // 从预览返回时仍是原来的取消原因，返回本身不得提交。
  fireEvent.click(screen.getByRole('button', { name: '返回修改' }));
  expect(await screen.findByLabelText('取消原因')).toHaveValue(reason);
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '核对' }));
  const submit = await screen.findByRole('button', { name: '确认取消采集' });
  expect(api).toHaveBeenCalledWith(path + '/impact-preview', {
    method: 'POST',
    body: { action: 'CANCEL_COLLECTION', expectedVersion: 10, proposal: { reason } },
  });
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(submit);
  expect(mutation).toHaveBeenCalledWith(
    path + '/cancel',
    'POST',
    { reason, expectedVersion: 10, reviewToken: 'latest' },
    'collections.cancel',
    expect.any(String),
  );
});

/** 终态任务的重试按原始编号创建新任务，不能把原任务当成新回执。 */
it('重置采集筛选并重试原任务，核对失败后保留原详情，成功转到新任务', async () => {
  const task = {
    taskId: '6',
    sourceId: '1',
    taskNo: 'COL-006',
    state: 'FAILED',
    actor: { id: '1', name: '操作员' },
    triggerKind: 'MANUAL',
    scopeLabel: '全部对象',
    version: 3,
  };
  const review = vi
    .fn()
    .mockRejectedValueOnce(new Error('配置变化'))
    .mockResolvedValue({ changes: [], affected: [], warnings: [], reviewToken: 'checked' });
  vi.mocked(mutation).mockReset().mockResolvedValue({ taskId: '8' });
  vi.mocked(api)
    .mockClear()
    .mockImplementation(async (path, options) => {
      if (path.includes('/options?'))
        return [{ id: '1', version: 7, name: '导出样本', lifecycle: 'ENABLED' }];
      if (path.endsWith('/impact-preview')) return review(options?.body);
      if (path === '/collection-tasks/6') return task;
      if (path === '/collection-tasks/8')
        return { ...task, taskId: '8', taskNo: 'COL-008', state: 'SUCCEEDED', snapshotId: '55' };
      return { items: [task], total: 21, pageNum: 1, pageSize: 10 };
    });
  renderPage(<CollectionPage />, '/collections?source=1&taskNoKeyword=COL', [
    'collections.view',
    'collections.retry',
    'catalog.view',
  ]);
  const click = async (name: string) =>
    fireEvent.click(await screen.findByRole('button', { name }));
  await screen.findByText(task.taskNo);
  await click('重置');
  await waitFor(() => expect(screen.getByLabelText('采集编号')).toHaveValue(''));
  fireEvent.click(await screen.findByText('2'));
  await waitFor(() =>
    expect(vi.mocked(api).mock.calls.some(([path]) => path.includes('pageNum=2'))).toBe(true),
  );
  fireEvent.click(await screen.findByText(task.taskNo));
  await click('重新采集');
  await waitFor(() => expect(review).toHaveBeenCalledOnce());
  expect(mutation).not.toHaveBeenCalled();
  await click('重新采集');
  await click('开始采集');
  await screen.findByText(/COL-008/);
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    '/datasources/1/collections',
    'POST',
    { expectedVersion: 7, retryOfTaskId: '6', reviewToken: 'checked' },
    'collections.retry',
  ]);
});

it('取消前任务已经结束，不能继续使用排队时的版本提交', async () => {
  vi.stubGlobal(
    'EventSource',
    class {
      addEventListener = vi.fn();
      close = vi.fn();
    },
  );
  const task = {
    taskId: '6',
    sourceId: '1',
    taskNo: 'COL-006',
    state: 'QUEUED',
    actor: { id: '1', name: '操作员' },
    triggerKind: 'MANUAL',
    scopeLabel: '全部对象',
    version: 3,
  };
  let ended = false;
  vi.mocked(mutation).mockReset();
  vi.mocked(api)
    .mockClear()
    .mockImplementation(async (path) => {
      if (path.includes('/options?'))
        return [{ id: '1', version: 7, name: '导出样本', lifecycle: 'ENABLED' }];
      if (path === '/collection-tasks/6')
        return ended ? { ...task, state: 'SUCCEEDED', version: 4 } : task;
      return { items: [task], total: 1, pageNum: 1, pageSize: 10 };
    });
  renderPage(<CollectionPage />, '/collections?source=1&task=6', [
    'collections.view',
    'collections.cancel',
  ]);
  fireEvent.click(await screen.findByRole('button', { name: '取消采集' }));
  fireEvent.change(await screen.findByLabelText('取消原因'), { target: { value: '停止维护' } });
  ended = true;
  fireEvent.click(screen.getByRole('button', { name: '核对' }));
  await waitFor(() => expect(screen.queryByLabelText('取消原因')).toBeNull());
  expect(vi.mocked(api).mock.calls.some(([path]) => path.endsWith('/impact-preview'))).toBe(false);
  expect(mutation).not.toHaveBeenCalled();
});
