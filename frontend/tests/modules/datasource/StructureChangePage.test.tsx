import { fireEvent, screen, waitFor } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api, mutation, ApiError } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { StructureChanges } from '../../../src/modules/datasource/StructureChangePage';

// 保留来源路由和真实权限显示逻辑，仅替换业务回包。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 更新证据存在时应从旧记录查看后继，不允许继续核实旧观察。
 */
it('核对接续变化及确认结论，不能从无记录权的入口读取原采集', async () => {
  const old = {
    changeId: '30',
    successorChangeId: '31',
    factState: 'PENDING',
    changeType: 'IDENTITY_UNCERTAIN',
    attributeKind: 'IDENTITY',
    target: 'test.sample',
    stage: 'COMPLETED',
  };
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/datasources/4/changes/30') return old;
    if (path === '/datasources/4/changes/31') {
      return {
        ...old,
        changeId: '31',
        factState: 'CONFIRMED',
        successorChangeId: null,
        stage: 'KNOWLEDGE_IN_PROGRESS',
        latestReview: { decision: 'SAME_OBJECT', evidenceText: '已核对原标识' },
      };
    }
    return { items: [], pageNum: 1, pageSize: 10, total: 0 };
  });
  renderPage(<StructureChanges source="4" />, '/catalog?source=4&change=30', [
    'catalog.view',
    'collections.review',
  ]);
  const next = await screen.findByRole('button', { name: '查看后续变化' });
  expect(screen.queryByText('核实变化')).toBeNull();
  expect(screen.queryByText('查看来源采集')).toBeNull();
  fireEvent.click(next);
  await waitFor(() => expect(screen.getByText('仍为原对象')).toBeVisible());
  expect(screen.getByText('知识处理中')).toBeVisible();
  expect(screen.queryByText('核实变化')).toBeNull();
});

/** 核实失败后保留对象、来源任务和已录入依据，核对后提交当前修订。 */
it('按任务筛选字段变化，区分可空和默认值，预览失败后重新核实', async () => {
  const change = {
    changeId: '8',
    version: 5,
    factState: 'PENDING',
    attributeKind: 'COLUMN',
    changeType: 'COLUMN_CHANGED',
    stage: 'PENDING',
    target: 'lab.samples',
    before: { name: 'result', nullable: true, defaultValue: null },
    after: { name: 'result', nullable: false, defaultValue: '0' },
  };
  const review = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(409001, '需要重试'))
    .mockResolvedValue({ changes: [], affected: [], warnings: [], reviewToken: 'review-1' });
  vi.mocked(api)
    .mockClear()
    .mockImplementation(async (path, options) => {
      if (path.endsWith('/impact-preview')) return review(options?.body);
      if (path.endsWith('/changes/8')) return change;
      return { items: [change], total: 14, pageSize: 10, pageNum: 1 };
    });
  vi.mocked(mutation).mockResolvedValue({ targetId: '8' });
  renderPage(<StructureChanges source="4" />, '/collections/changes?source=4&taskId=7', [
    'catalog.view',
    'collections.review',
  ]);
  const click = async (name: string) =>
    fireEvent.click(await screen.findByRole('button', { name }));
  const latest = () =>
    new URL(vi.mocked(api).mock.calls.at(-1)![0], 'https://fixture.test').searchParams;
  await screen.findByText('lab.samples');
  fireEvent.change(screen.getByLabelText('变化对象'), { target: { value: 'result' } });
  await click('查询');
  await waitFor(() => expect(latest().get('keyword')).toBe('result'));
  await click('重置');
  await waitFor(() => expect(screen.getByLabelText('变化对象')).toHaveValue(''));
  fireEvent.click(await screen.findByText('2'));
  await waitFor(() => expect(latest().get('pageNum')).toBe('2'));
  expect(latest().get('taskId')).toBe('7');
  expect(latest().has('keyword')).toBe(false);
  await click('查看详情');
  await screen.findByText('未设置');
  expect(screen.getByText('是')).toBeInTheDocument();
  expect(screen.getByText('否')).toBeInTheDocument();
  await click('核实变化');
  fireEvent.mouseDown(await screen.findByLabelText('核实结论'));
  fireEvent.click(await screen.findByText('确认变化'));
  fireEvent.change(screen.getByLabelText('依据'), { target: { value: '已比对源端约束' } });
  await click('核对');
  await waitFor(() => expect(review).toHaveBeenCalledOnce());
  expect(mutation).not.toHaveBeenCalled();
  await click('核对');
  await click('确认核实');
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    '/datasources/4/changes/8/reviews',
    'POST',
    {
      expectedVersion: 5,
      proposal: { decision: 'CONFIRM', evidence: '已比对源端约束' },
      reviewToken: 'review-1',
    },
    'collections.review',
  ]);
});
