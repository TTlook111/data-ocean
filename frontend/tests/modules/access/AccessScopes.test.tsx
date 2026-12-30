import { focusManager } from '@tanstack/react-query';
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { AccessScopes } from '../../../src/modules/access/ScopePages';

// 按实际查询缓存和窗口重新获焦机制复核访问范围。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));
const rule = { id: '1', name: '显示范围', content: '仅显示已审核条目' };
const current = {
  source: { id: '4', name: '样本来源' },
  rules: [rule],
  origins: [{ id: '5', kind: 'REQUEST', originId: '8', originName: '申请 8', rules: [rule] }],
};

afterEach(() => {
  // 恢复由环境决定焦点的默认行为。
  focusManager.setFocused(undefined);
  vi.mocked(api).mockClear();
});

/**
 * 通过列表进入实际详情，随后返回已打开的浮层。
 */
async function openScope() {
  renderPage(<AccessScopes userId="9" />, '/iam/users', ['grants.view']);
  fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));
  const detail = within(await screen.findByRole('dialog'));
  await waitFor(() => expect(detail.getByText(rule.content)).toBeVisible());
  expect(detail.getByRole('button', { name: '查看申请' })).toBeVisible();
  return detail;
}

/**
 * 后台窗口切回当前页面，触发服务端重新核权。
 */
async function resume() {
  await act(async () => {
    focusManager.setFocused(false);
    focusManager.setFocused(true);
  });
}

it('详情打开后失权，撤下缓存中的来源名称、有效标签和规则', async () => {
  vi.mocked(api).mockResolvedValueOnce([current]).mockRejectedValue(new ApiError(403003, '已失权'));
  const detail = await openScope();
  await resume();
  expect(await detail.findByText('当前无权查看这些内容')).toBeVisible();
  expect(detail.queryByText(current.source.name)).toBeNull();
  expect(detail.queryByText('已生效')).toBeNull();
  expect(detail.queryByText(rule.content)).toBeNull();
  expect(detail.queryByRole('button', { name: '查看申请' })).toBeNull();
});

it('重新核对期间来源已经失效，保留结束状态并移除旧规则', async () => {
  vi.mocked(api).mockResolvedValueOnce([current]).mockResolvedValue([]);
  const detail = await openScope();
  await resume();
  expect(await detail.findByText('已结束')).toBeVisible();
  expect(detail.queryByText(rule.content)).toBeNull();
  expect(detail.queryByRole('button', { name: '查看申请' })).toBeNull();
});
