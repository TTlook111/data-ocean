import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { CollectionPage } from './CollectionPage';
import { api, mutation } from '../../shared/api';
import { renderPage } from '../../shared/test/renderPage';

/**
 * 保留真实交互与提交逻辑，只替换读写接口。
 */
vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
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
  vi.stubGlobal(
    'EventSource',
    class {
      /**
       * 测试不接收任务推送。
       */
      addEventListener() {}
      /**
       * 卸载时结束模拟订阅。
       */
      close() {}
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
