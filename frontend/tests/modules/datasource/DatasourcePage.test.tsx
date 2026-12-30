import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { DatasourcePage } from '../../../src/modules/datasource/DatasourcePage';

// jsdom 缺少元素滚动接口，实际滚动位置在浏览器验收，测试仍检查焦点。
Object.defineProperty(HTMLElement.prototype, 'scroll', { configurable: true, value: vi.fn() });

// 只替换网络，使用真实连接表单和核对入口。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

/**
 * 同一次成功采集只显示一次时间，失败时保留上次成功和最新任务的各自时间。
 */
it('数据源列表精简版本与重复时间，详情保留完整发行版', async () => {
  const lastSuccessfulAt = '2026-12-14T11:00:00+08:00';
  const source = {
    // 数据源与完整检测结果。
    id: '1',
    name: '商品库',
    databaseType: 'MYSQL',
    detectedVersion: '8.0.46-0ubuntu0.24.04.3',
    lifecycle: 'ENABLED',
    // 快照提交后隔数秒才登记任务结束，列表仍只显示一次该分钟。
    latestTaskState: 'SUCCEEDED',
    latestTaskEndedAt: '2026-12-14T11:00:03+08:00',
    lastSuccessfulAt,
  };
  /**
   * 第二个来源在成功后又发生了失败，不能丢失任意一次时间。
   */
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/datasources/1')
      return { source, configuration: { databaseType: 'MYSQL' }, schedule: { state: 'DISABLED' } };
    const failed = {
      ...source,
      id: '2',
      name: '库存库',
      latestTaskState: 'FAILED',
      latestTaskEndedAt: '2026-12-15T12:00:00+08:00',
    };
    return { items: [source, failed], pageNum: 1, pageSize: 10, total: 2 };
  });
  renderPage(<DatasourcePage />, '/datasources', ['sources.view']);
  const entry = await screen.findByText('商品库');
  expect(screen.getAllByText('8.0.46')).toHaveLength(2);
  expect(screen.getAllByText(/2026-12-14/)).toHaveLength(2);
  expect(screen.getByText(/2026-12-15/)).toBeVisible();
  fireEvent.click(entry);
  const detail = within(await screen.findByRole('dialog'));
  await waitFor(() => expect(detail.getByText(source.detectedVersion)).toBeVisible());
  // 测试视口未达到桌面双列断点，状态与修订、完整日期分别占行。
  expect(detail.getByText('配置状态').closest('tr')).not.toBe(
    detail.getByText('配置修订').closest('tr'),
  );
  expect(detail.getByText('状态').closest('tr')).not.toBe(
    detail.getByText('下次采集').closest('tr'),
  );
});

/**
 * 在真实的来源详情中恢复待处理操作，只替换回执请求的网络响应。
 */
async function openPendingCredential(read: () => Promise<unknown>) {
  const source = { id: '19', name: '测试来源', databaseType: 'MYSQL', lifecycle: 'ENABLED' };
  /**
   * 通过准确的来源编号和更换编号读取，不允许把写请求误当成回执查询。
   */
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/datasources/19') {
      // 新页面没有发起时的命令，但来源详情保留实际变更编号。
      return {
        source,
        configuration: { databaseType: 'MYSQL' },
        schedule: { state: 'BUSY' },
        pendingCredentialChangeId: 'change-9',
      };
    }
    if (path === '/datasources/19/credential-changes/change-9') {
      // 首次进入与手动重试必须使用同一条回执路径。
      return read();
    }
    return { items: [source], pageNum: 1, pageSize: 10, total: 1 };
  });
  renderPage(<DatasourcePage />, '/datasources', ['sources.view', 'sources.edit']);
  fireEvent.click(await screen.findByText('测试来源'));
  fireEvent.click(await screen.findByRole('button', { name: '查看更换进度' }));
}

/**
 * 刷新来源后仍须回到原更换编号，不应允许再次输入凭据。
 */
it('重新进入切换中的来源只读取已提交的凭据操作', async () => {
  await openPendingCredential(async () => ({
    state: 'PENDING_STOP',
    blockingTaskId: 'collection-9',
  }));
  // 详情抽屉和回执弹窗依次出现，等待第二层完成展示。
  await waitFor(() => expect(screen.getByText('collection-9')).toBeVisible());
  expect(screen.queryByLabelText('数据库密码')).toBeNull();
  expect(screen.queryByText('编辑连接')).toBeNull();
  expect(screen.queryByText('测试新凭据')).toBeNull();
});

/**
 * 临时读取失败允许就地恢复，不重复提交凭据，也不把底层错误暴露给用户。
 */
it('凭据回执读取失败后只重读原操作', async () => {
  const read = vi
    .fn()
    .mockRejectedValueOnce(new Error('network disconnected'))
    .mockResolvedValue({ state: 'PENDING_STOP', blockingTaskId: 'collection-9' });
  await openPendingCredential(read);
  const retry = await screen.findByRole('button', { name: '重新加载' });
  expect(screen.queryByText('network disconnected')).toBeNull();
  fireEvent.click(retry);
  // 回执可能先于弹窗完成进入，等原任务号实际可见后再验证重读次数。
  await waitFor(() => expect(screen.getByText('collection-9')).toBeVisible());
  expect(read).toHaveBeenCalledTimes(2);
  expect(screen.queryByLabelText('数据库密码')).toBeNull();
  expect(vi.mocked(api).mock.calls.some(([, options]) => options?.method === 'POST')).toBe(false);
});

/**
 * 无权读取时移除重试入口，不显示凭据输入或之前的任务信息。
 */
it('凭据回执失权时显示统一权限状态', async () => {
  await openPendingCredential(vi.fn().mockRejectedValue(new ApiError(403001, '操作已受限')));
  // 详情抽屉与回执弹窗先后进入，等回执实际可见后再断言权限反馈。
  await waitFor(() => expect(screen.getByText('当前无权查看这些内容')).toBeVisible());
  expect(screen.queryByRole('button', { name: '重新加载' })).toBeNull();
  expect(screen.queryByLabelText('数据库密码')).toBeNull();
});

/**
 * 进入新建连接，记录测试与预览提交的实际参数。
 */
async function openEditor() {
  const writes = vi.fn();
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (options?.method === 'POST') {
      // 模拟成功核对，不连接真实数据库。
      writes(path, options.body);
      return { changes: [], affected: [], warnings: [], reviewToken: 'test' };
    }
    return { items: [], pageNum: 1, pageSize: 10, total: 0 };
  });
  renderPage(<DatasourcePage />, '/datasources', [
    'sources.view',
    'sources.create',
    'sources.test',
  ]);
  fireEvent.click(await screen.findByRole('button', { name: '新增数据源' }));
  const editor = within(await screen.findByRole('dialog'));
  fireEvent.change(editor.getByLabelText('数据源名称'), { target: { value: '测试源' } });
  return writes;
}

/**
 * 超限数值不得在失焦或提交时被钳制成一个可用端口。
 */
it('端口超限时保留输入并拦截连接测试和草稿预览', async () => {
  const writes = await openEditor();
  for (const label of ['连接地址', '数据库', '数据库只读账号', '数据库密码']) {
    // 填齐其他连接必填项，确保阻止请求的是端口校验。
    fireEvent.change(screen.getByLabelText(label), { target: { value: 'fixture' } });
  }
  const port = screen.getByRole('spinbutton', { name: /端口/ });
  fireEvent.change(port, { target: { value: '99999' } });
  fireEvent.blur(port);
  expect(port).toHaveDisplayValue('99999');
  expect(await screen.findByText('请输入 1～65535 的整数')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '测试连接' }));
  await waitFor(() => expect(port).toHaveFocus());
  fireEvent.blur(port);
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
  await waitFor(() => expect(port).toHaveFocus());
  expect(writes).not.toHaveBeenCalled();

  // 改到合法上限，预览使用用户明确填写的数值。
  fireEvent.change(port, { target: { value: '65535' } });
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
  await waitFor(() => expect(writes).toHaveBeenCalledTimes(1));
  expect(writes.mock.calls[0][1].proposal.configuration.port).toBe(65535);
});

/**
 * 先转成 JavaScript 数字会让略高于上限的小数变成合法端口。
 */
it('端口校验不能因浮点舍入放过超限小数', async () => {
  const writes = await openEditor();
  const port = screen.getByRole('spinbutton', { name: /端口/ });
  const raw = '65535.000000000001';
  fireEvent.change(port, { target: { value: raw } });
  fireEvent.blur(port);
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
  expect(port).toHaveDisplayValue(raw);
  await waitFor(() => expect(port).toHaveFocus());
  expect(writes).not.toHaveBeenCalled();
});

/**
 * 运行参数收起后仍须校验，草稿允许端口留空并接受零次重试。
 */
it('自动展开错误运行参数并保留草稿的可选端口', async () => {
  const writes = await openEditor();
  fireEvent.change(screen.getByRole('spinbutton', { name: /端口/ }), { target: { value: '' } });
  const toggle = screen.getByRole('button', { name: /运行与定时采集/ });
  fireEvent.click(toggle);
  const retry = screen.getByRole('spinbutton', { name: /重试上限/ });
  fireEvent.change(retry, { target: { value: '5.5' } });
  fireEvent.blur(retry);
  fireEvent.click(toggle);
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
  await waitFor(() => expect(toggle).toHaveAttribute('aria-expanded', 'true'));
  await waitFor(() => expect(retry).toHaveFocus());
  expect(retry).toHaveDisplayValue('5.5');
  expect(writes).not.toHaveBeenCalled();
  fireEvent.change(retry, { target: { value: '0' } });
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
  await waitFor(() => expect(writes).toHaveBeenCalledTimes(1));
  expect(writes.mock.calls[0][1].proposal.runtimePolicy.retryLimit).toBe(0);
});
