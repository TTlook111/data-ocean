import { useQueryClient } from '@tanstack/react-query';
import { fireEvent, screen } from '@testing-library/react';
import { Route, Routes, useLocation, useNavigate } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { KnowledgeDocumentPage } from '../../../src/modules/knowledge/KnowledgeDocumentPage';
import { KnowledgePage } from '../../../src/modules/knowledge/KnowledgePage';
import { KnowledgePlanPage } from '../../../src/modules/knowledge/KnowledgePlanPage';

/**
 * 保留真实路由、查询缓存和下拉交互，只替换网络请求。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

// 第一项可回看历史，第二项是首次进入时应选中的启用源。
const archived = { id: '1', name: '历史库', lifecycle: 'RETIRED' };
const current = { id: '2', name: '商品库', lifecycle: 'ENABLED' };
const options = '/datasources/options?purpose=KNOWLEDGE';

/**
 * 文档名称标明实际被请求的源，能区分错读、未读和正确读取。
 */
beforeEach(() => {
  vi.mocked(api).mockImplementation(async (path) => {
    // 数据源列表与文档列表分别读取。
    if (path === options) return [archived, current];
    const title = path.startsWith('/knowledge/sources/2/') ? '商品说明' : '历史说明';
    return { items: [{ id: '8', title, state: 'DRAFT', version: 1 }], total: 1, pageNum: 1 };
  });
});

/**
 * 在同一页面实例核对地址、浏览器回退和可见范围变化。
 */
function Navigation() {
  const location = useLocation();
  const navigate = useNavigate();
  const cache = useQueryClient();
  return (
    <>
      {/* 模拟原源从本次可选范围消失，仍有另一个源可供选择。 */}
      <button onClick={() => cache.setQueryData(['datasource-options', 'KNOWLEDGE'], [archived])}>
        移除商品库
      </button>
      <button onClick={() => navigate(-1)}>后退</button>
      <output aria-label="当前地址">{location.pathname + location.search}</output>
    </>
  );
}

/**
 * 开放文档写权限，确保无效来源本身就能阻断办理。
 */
function openKnowledge(path: string) {
  renderPage(
    <>
      <Navigation />
      {/* 直达编辑或规划时也必须先核实原来源。 */}
      <Routes>
        <Route path="/knowledge" element={<KnowledgePage />} />
        <Route path="/knowledge/:id" element={<KnowledgeDocumentPage />} />
        <Route path="/knowledge/plans/:id" element={<KnowledgePlanPage />} />
      </Routes>
    </>,
    path,
    ['knowledge.view', 'knowledge.edit', 'knowledge.generate', 'governance.view'],
  );
}

/**
 * 即使有其他启用源，也只能在用户明确选择后读取文档和开放操作。
 */
it('无效来源不读取其他文档，手选后清除旧条件，后退再次阻断', async () => {
  const path = '/knowledge?source=999&keyword=old&pageNum=3&pageSize=20';
  openKnowledge(path);
  await screen.findByText(/所选数据源不可用/);
  expect(screen.getByLabelText('当前地址')).toHaveTextContent(path);
  expect(api).toHaveBeenCalledTimes(1);
  expect(api).toHaveBeenCalledWith(options);
  expect(screen.queryByLabelText('知识文档列表')).toBeNull();
  expect(screen.queryByText(/新增文档|生成知识文档|查看治理依据/)).toBeNull();
  expect(screen.getByLabelText('文档名称')).toBeDisabled();

  // 重选后只允许查询新源的第一页，浏览器回退不能继续使用它的缓存。
  fireEvent.mouseDown(screen.getByRole('combobox', { name: '当前数据源' }));
  fireEvent.click(
    await screen.findByText('商品库', { selector: '.ant-select-item-option-content' }),
  );
  expect(await screen.findByText('商品说明')).toBeVisible();
  expect(screen.getByLabelText('当前地址')).toHaveTextContent('/knowledge?source=2&pageSize=20');
  expect(api).toHaveBeenLastCalledWith('/knowledge/sources/2/documents?pageNum=1&pageSize=20');
  expect(screen.getByText('编辑草稿')).toBeVisible();
  fireEvent.click(screen.getByText('后退'));
  await screen.findByText(/所选数据源不可用/);
  expect(screen.queryByText('商品说明')).toBeNull();
  expect(screen.getByText('选择数据源')).toBeVisible();
  expect(api).toHaveBeenCalledTimes(2);
});

/**
 * 无来源与明确指定来源分开处理，源选项刷新不能重新决定工作对象。
 */
it.each(['/knowledge', '/knowledge?source=2'])(
  '当前源失效时清空原内容并等待重选 %s',
  async (path) => {
    openKnowledge(path);
    await screen.findByText('商品说明');
    fireEvent.click(screen.getByText('移除商品库'));
    await screen.findByText(/所选数据源不可用/);
    expect(screen.queryByText('商品说明')).toBeNull();
    expect(screen.queryByText('编辑草稿')).toBeNull();
    expect(api).toHaveBeenCalledTimes(2);
  },
);

/**
 * 已指定且允许回看的历史来源不被优先启用规则替换。
 */
it('明确选择历史源时保留只读回看', async () => {
  openKnowledge('/knowledge?source=1');
  await screen.findByText('历史说明');
  expect(screen.queryByText('编辑草稿')).toBeNull();
  expect(screen.getByRole('button', { name: '新增文档' })).toBeDisabled();
  expect(api).toHaveBeenLastCalledWith('/knowledge/sources/1/documents?pageNum=1&pageSize=10');
});

/**
 * 没有选项时区分初次进入和所选源已经失效。
 */
it.each([
  ['/knowledge', '暂无可选数据源'],
  ['/knowledge?source=999', '所选数据源不可用'],
])('没有其他选项时不引导选择不存在的数据源 %s', async (path, message) => {
  vi.mocked(api).mockResolvedValueOnce([]);
  openKnowledge(path);
  await screen.findByText(message);
  expect(screen.getByRole('combobox', { name: '当前数据源' })).toBeDisabled();
  expect(screen.queryByText('请重新选择数据源')).toBeNull();
  expect(api).toHaveBeenCalledTimes(1);
});

/**
 * 接口暂时失败时让用户重试，重试成功仍须核对原来源。
 */
it('来源读取失败后重试不会选中其他源', async () => {
  vi.mocked(api).mockRejectedValueOnce(new Error('来源读取失败'));
  openKnowledge('/knowledge?source=999');
  fireEvent.click(await screen.findByText('重新加载'));
  expect(await screen.findByText('所选数据源不可用')).toBeVisible();
  expect(api).toHaveBeenCalledTimes(2);
});

/**
 * 空值和多值都不是未指定来源，不能替用户猜测。
 */
it.each(['source=', 'source=2&source=1'])('来源参数不明确时保留原地址 %s', async (search) => {
  const path = '/knowledge?' + search;
  openKnowledge(path);
  await screen.findByText('所选数据源不可用');
  expect(screen.getByLabelText('当前地址')).toHaveTextContent(path);
  expect(api).toHaveBeenCalledTimes(1);
});

/**
 * 用户重选只打开新来源的列表，不在其他源重放原来的详情、草稿或规划。
 */
it.each(['new', '8', 'plans/new', 'plans/7'])(
  '失效的直达地址只能重选后返回列表 %s',
  async (entry) => {
    openKnowledge('/knowledge/' + entry + '?source=999&revisionId=7');
    await screen.findByText('所选数据源不可用');
    expect(api).toHaveBeenCalledTimes(1);
    expect(screen.queryByText('保存草稿')).toBeNull();
    fireEvent.mouseDown(screen.getByRole('combobox', { name: '当前数据源' }));
    fireEvent.click(
      await screen.findByText('商品库', { selector: '.ant-select-item-option-content' }),
    );
    await screen.findByText('商品说明');
    expect(screen.getByLabelText('当前地址').textContent).toBe('/knowledge?source=2');
  },
);
