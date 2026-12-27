import { fireEvent, screen, waitFor } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api } from '../../shared/api';
import { renderPage } from '../../shared/test/renderPage';
import { StructureChanges } from './StructureChangePage';

// 保留来源路由和真实权限显示逻辑，仅替换业务回包。
vi.mock('../../shared/api', async (original) => ({
  ...(await original<typeof import('../../shared/api')>()),
  api: vi.fn(),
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
