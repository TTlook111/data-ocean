import { fireEvent, screen, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { RequestsPage } from './RequestsPage';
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
 * 同一表单从草稿核对返回后，正式提交也应使用最后一次核对的动作。
 */
it.each([true, false])('访问申请按核对动作显示确认按钮和结果，草稿为 %s', async (draft) => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.includes('/submission-preview')) {
      // 核对通过，不提前写入。
      return { affected: [], changes: [], warnings: [], reviewToken: 'review' };
    }
    return { items: [], total: 0, pageNum: 1, pageSize: 10 };
  });
  vi.mocked(mutation).mockResolvedValue({});
  renderPage(<RequestsPage mine />, '/my-requests', ['my-requests.apply', 'my-requests.view']);
  fireEvent.click(await screen.findByRole('button', { name: '申请额外数据访问' }));
  const editor = within(await screen.findByRole('dialog'));
  fireEvent.change(editor.getByLabelText('业务用途'), { target: { value: '核对周报表' } });
  fireEvent.change(editor.getByLabelText('需要的数据'), { target: { value: '本周门店销量' } });
  fireEvent.click(editor.getByRole('button', { name: '保存草稿' }));
  await editor.findByText('核对申请数据访问');
  expect(editor.queryByText('确认提交')).toBeNull();
  if (!draft) {
    // 返回后切换为正式申请，不得继续沿用草稿。
    fireEvent.click(editor.getByText('返回修改'));
    fireEvent.click(editor.getByRole('button', { name: '核对' }));
    await editor.findByText('核对申请数据访问');
  }
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(editor.getByRole('button', { name: draft ? '保存草稿' : '确认提交' }));
  expect(await screen.findByText(draft ? '草稿已保存' : '访问申请已提交')).toBeVisible();
  expect(mutation).toHaveBeenCalledWith(
    '/access/my-requests',
    'POST',
    expect.objectContaining({ draft }),
    'my-requests.apply',
    expect.any(String),
  );
});
