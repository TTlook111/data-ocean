import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { renderRoutedPage } from '../../helpers/renderPage';
import { Routes, Route } from 'react-router';
import { CatalogPage, CatalogObjectPage } from '../../../src/modules/datasource/CatalogPage';
// 只隔离网络边界，保留实际的表单、核对弹窗和失败恢复。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
const preview = { changes: [], affected: [], warnings: [], reviewToken: 'checked' };
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));

const source = { id: '7', version: 6, name: '航测库', lifecycle: 'ENABLED' };
const object = {
  qualifiedName: 'survey.site',
  objectType: 'TABLE',
  objectId: '9',
  observationId: '21',
  snapshotId: '13',
  catalogStates: ['COLLECTED'],
};
/** 真实路由在表结构和当前目录之间保留来源、快照和定位信息。 */
function openCatalog() {
  const changes = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '重试'))
    .mockResolvedValue({ items: [], total: 2 });
  const impact = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(409001, '连接有变化'))
    .mockResolvedValue(preview);
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.startsWith('/datasources/options?')) return [source];
    if (path.includes('/changes?')) return changes();
    if (path.endsWith('/impact-preview')) return impact(options?.body);
    if (path.includes('/objects/'))
      return {
        object,
        columns: [
          { ordinal: 1, name: 'site_id', type: 'bigint', nullable: false, generated: true },
          { ordinal: 2, name: 'label', type: 'text', nullable: true, defaultValue: '' },
          { ordinal: 3, name: 'region', type: 'int', nullable: true },
        ],
        primaryKeys: [{ name: 'pk_site', field: 'site_id' }],
        foreignKeys: [
          { field: 'region', referencedObject: 'survey.region', referencedField: 'id' },
        ],
        indexes: [],
      };
    return {
      currentSnapshotId: '13',
      page: { items: [object], total: 25, pageNum: 1, pageSize: 10 },
    };
  });
  vi.mocked(mutation).mockResolvedValue({ taskId: 'job-17' });
  return {
    impact,
    ...renderRoutedPage(
      <Routes>
        <Route path="/catalog" element={<CatalogPage />} />
        <Route path="/catalog/:id" element={<CatalogObjectPage />} />
        <Route path="/collections" element={<div>采集记录</div>} />
      </Routes>,
      '/catalog?source=7',
      ['catalog.view', 'collections.collect', 'collections.view'],
    ),
  };
}
it('结构变化读取失败可单独恢复，主键、生成列和空默认值仍来自被选快照', async () => {
  const { router } = openCatalog();
  await screen.findByText(object.qualifiedName);
  fireEvent.change(screen.getByLabelText('对象名或解释'), { target: { value: 'site' } });
  await press('查询');
  await waitFor(() => expect(router.state.location.search).toContain('objectKeyword=site'));
  await press('重置');
  await waitFor(() => expect(screen.getByLabelText('对象名或解释')).toHaveValue(''));
  fireEvent.click(await screen.findByText('2'));
  await waitFor(() => expect(router.state.location.search).toContain('pageNum=2'));
  fireEvent.click(await screen.findByText(object.qualifiedName));
  await screen.findByText('由数据库生成');
  expect(vi.mocked(api).mock.calls.map(([path]) => path)).toContain(
    '/datasources/7/objects/9?snapshotId=13',
  );
  expect(screen.getByText('site_id').closest('tr')).toHaveTextContent('主键');
  expect(screen.getByText('label').closest('tr')).toHaveTextContent("''");
  expect(screen.getByText('region').closest('tr')).toContainElement(screen.getByTitle('无默认值'));
  expect(screen.getByText(/survey.region.id/)).toBeVisible();
  await press('重新检查变化');
  await press('查看结构变化（2）');
  await waitFor(() => expect(router.state.location.search).toContain('objectId=9'));
  expect(router.state.location.search).toContain('tab=changes');
});
it('目录发起采集在核对失败后可重试，提交后按实际回执进入任务', async () => {
  const { router, impact } = openCatalog();
  await screen.findByText(object.qualifiedName);
  await press('发起采集');
  await waitFor(() => expect(impact).toHaveBeenCalledOnce());
  expect(mutation).not.toHaveBeenCalled();
  await press('发起采集');
  await press('开始采集');
  await screen.findByText('采集记录');
  expect(router.state.location.search).toBe('?source=7&task=job-17');
  expect(vi.mocked(mutation).mock.calls[0].slice(0, 4)).toEqual([
    '/datasources/7/collections',
    'POST',
    { expectedVersion: 6, retryOfTaskId: undefined, reviewToken: 'checked' },
    'collections.collect',
  ]);
});
