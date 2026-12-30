import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import {
  BatchRollbackDialog,
  PublicationBatchResult,
  RollbackHistory,
} from '../../../src/modules/knowledge/KnowledgeBatchActions';
// 保留命令恢复和批次查询，限定合成回执。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
const path = '/knowledge/sources/2/publication-batches/12';
const entry = {
  documentId: '10',
  title: '仪表计数',
  publishedBindingId: '13',
  publishedRevision: 4,
  currentBindingId: '15',
  currentRevision: 3,
  targetBindingId: '15',
  targetRevision: 3,
  paused: true,
};
const result = {
  id: '12',
  rows: [entry],
  status: 'ROLLED_BACK',
  rollback: { reason: '结果不符', actor: '验收用户', at: '2026-12-12T01:00:00Z' },
};
const mount = () =>
  renderRoutedPage(<BatchRollbackDialog source="2" id="12" close={vi.fn()} />, '/releases', [
    'versions.rollback',
  ]);
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
  sessionStorage.clear();
});

it('整批回退范围不完整不能提交，版本冲突保留原因重新核对，原发布与当前链接分别定位', async () => {
  const preview = vi
    .fn()
    .mockResolvedValueOnce({ reviewToken: 'bad', rows: [{ ...entry, targetBindingId: null }] })
    .mockResolvedValueOnce({ reviewToken: 'old', rows: [entry] })
    .mockResolvedValue({ reviewToken: 'fresh', rows: [entry] });
  vi.mocked(api).mockImplementation(async (url) =>
    url.endsWith('/rollback-preview') ? preview() : result,
  );
  vi.mocked(mutation)
    .mockRejectedValueOnce(new ApiError(409001, '范围已变化'))
    .mockResolvedValue({ targetId: '12' });
  mount();
  await screen.findByText('回退范围不完整，请重新加载');
  expect(screen.getByRole('button', { name: '确认整批回退' })).toBeDisabled();
  await press('重新加载');
  await screen.findByText(entry.title);
  await press('确认整批回退');
  await screen.findByText('请填写回退原因');
  fireEvent.change(screen.getByLabelText('回退原因'), { target: { value: ' 结果不符 ' } });
  await press('取消');
  await press('继续核对');
  await press('确认整批回退');
  await press('重新核对范围');
  await waitFor(() => expect(screen.getByRole('button', { name: '确认整批回退' })).toBeEnabled());
  expect(screen.getByLabelText('回退原因')).toHaveValue(' 结果不符 ');
  await press('确认整批回退');
  await screen.findByText('已回退');
  expect(screen.getByRole('link', { name: 'r4' })).toHaveAttribute(
    'href',
    '/releases/versions/13?source=2&tab=active',
  );
  expect(screen.getByRole('link', { name: 'r3' })).toHaveAttribute(
    'href',
    '/releases/versions/15?source=2&tab=active',
  );
  const [first, second] = vi.mocked(mutation).mock.calls;
  expect(first[4]).not.toBe(second[4]);
  expect(second.slice(0, 4)).toEqual([
    path + '/rollback',
    'POST',
    { reason: '结果不符', reviewToken: 'fresh' },
    'versions.rollback',
  ]);
});
it('重开待核实的回退不重投，保留原回退原因，结果读取失败只重新加载结果', async () => {
  const receipt = vi.fn().mockResolvedValue({ state: 'COMMITTED', target: { id: '12' } });
  const read = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '不可用'))
    .mockResolvedValue(result);
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.endsWith('/rollback-preview')) return { reviewToken: 'signed', rows: [entry] };
    if (url.startsWith('/commands/')) return receipt(url);
    return read();
  });
  vi.mocked(mutation).mockRejectedValueOnce(new Error('回执未知'));
  const { unmount } = mount();
  await screen.findByText(entry.title);
  fireEvent.change(screen.getByLabelText('回退原因'), { target: { value: '结果不符' } });
  await press('确认整批回退');
  await screen.findByText('核实原提交');
  unmount();
  mount();
  expect(await screen.findByDisplayValue('结果不符')).toBeDisabled();
  await press('核实原提交');
  await press('重新加载');
  await screen.findByText('已回退');
  expect(receipt).toHaveBeenCalledOnce();
  expect(mutation).toHaveBeenCalledOnce();
});
it('回退待核实时只发送核实操作，恢复后按整批当前结果关闭入口', async () => {
  const view = () =>
    renderRoutedPage(<PublicationBatchResult source="2" id="12" />, '/releases', [
      'versions.rollback',
    ]);
  let confirmed = false;
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/commands/')) {
      confirmed = true;
      return { state: 'COMMITTED', target: { id: '12' } };
    }
    return { ...result, status: confirmed ? 'ROLLED_BACK' : 'ROLLBACK_RECONCILE' };
  });
  vi.mocked(mutation).mockRejectedValueOnce(new Error('核实中断'));
  const first = view();
  await press('核实实际结果');
  await screen.findByText('核实原提交');
  first.unmount();
  view();
  await press('核实原提交');
  await screen.findByText('已回退');
  expect(mutation).toHaveBeenCalledOnce();
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    path + '/rollback-reconciliations',
    'POST',
    {},
    'versions.rollback',
  ]);
});

it('回退记录打开后失权，不保留旧版本编号和办理原因', async () => {
  vi.mocked(api)
    .mockResolvedValueOnce(result)
    .mockRejectedValue(new ApiError(403003, '权限已收回'));
  const { cache } = renderRoutedPage(
    <RollbackHistory source="2" path="/bindings/13" />,
    '/releases',
    ['releases.view'],
  );
  await screen.findByText('已回退');
  await act(async () => {
    await cache.invalidateQueries({ queryKey: ['knowledge-rollback-history'] });
  });
  await waitFor(() => expect(screen.queryByRole('link', { name: 'r4' })).toBeNull());
  expect(screen.queryByText(/结果不符/)).toBeNull();
  await screen.findByText('当前无权查看这些内容');
});
