import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { GovernanceDetailPage } from '../../../src/modules/governance/GovernanceDetailPage';

/**
 * 保留字段表单、真实路由和未保存拦截，只替换接口和测试身份。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
vi.mock('../../../src/shared/session', () => ({
  useSession: () => ({}),
  allowed: () => true,
}));

/**
 * 字段导航和条目详情独立读取，按同一份待处理清单回读确认结果。
 */
function openColumns(
  entry = '1',
  names = ['sku_id', 'store_id', 'region_id'],
  pending = ['1', '3'],
) {
  // 确认提交后模拟服务端刷新字段状态和下一项，列表与详情共享同一份事实。
  let confirmed = false;
  let preview = 0;
  vi.mocked(mutation).mockImplementation(async (path) => {
    // 只有实际提交了目标字段的确认才更新模拟待办。
    expect(path).toBe(
      '/governance/sources/1/objects/1/items/COLUMN/' + pending[0] + '/confirmations',
    );
    confirmed = true;
    return {};
  });
  const rows = names.map((name, index) => ({
    name,
    target: { kind: 'COLUMN', targetId: String(index + 1) },
  }));
  /**
   * 只确认当前清单的第一项，其他字段保持原状态。
   */
  function isConfirmed(id: string) {
    return !pending.includes(id) || (id === pending[0] && confirmed);
  }
  vi.mocked(api).mockImplementation(async (path) => {
    const url = new URL(path, 'http://localhost');
    if (url.pathname.endsWith('/columns')) {
      // 筛选范围独立于当前编辑目标。
      const term = url.searchParams.get('keyword') ?? '';
      const status = url.searchParams.get('status') ?? 'ALL';
      const items = rows.filter((row) => {
        // 已确认的字段从待处理移出。
        const done = isConfirmed(row.target.targetId);
        return row.name.includes(term) && (status === 'ALL' || done === (status === 'CONFIRMED'));
      });
      // 与字段接口一致，先按关键词和状态筛选，再按来源顺序分页。
      const pageNum = Number(url.searchParams.get('pageNum') ?? 1);
      const pageSize = Number(url.searchParams.get('pageSize') ?? 20);
      const start = (pageNum - 1) * pageSize;
      return {
        items: items.slice(start, start + pageSize).map((row) => ({
          ...row,
          state: isConfirmed(row.target.targetId) ? 'CONFIRMED' : 'DRAFT',
        })),
        total: items.length,
        pageNum,
        pageSize,
      };
    }
    if (path.endsWith('/generation-preview')) {
      // 每次核对产生独立凭据，用以识别过期后误用旧预览的回归。
      return { reviewToken: 'review-' + ++preview, notes: [] };
    }
    if (path.endsWith('/coverage')) {
      // 主动核对只读当前已保存值，普通空白无需形成待办。
      return { revisionId: null, missing: ['meaning'], notApplicable: ['businessTimeZone'] };
    }
    if (url.pathname.endsWith('/candidates')) {
      // 有权限的已确认项、已拒绝项和受限项分别进入原有栏目。
      const relation = url.searchParams.get('kind') === 'RELATION';
      // 可查看的候选从状态页跳转到详情后，仍需返回结构和资料依据。
      const basis = { structures: [], notes: [], foreignKey: false };
      const items = relation
        ? [
            { id: '11', state: 'REVIEW', definition: null },
            { id: '12', state: 'REJECTED', definition: { name: '错误连接' }, basis },
          ]
        : [{ id: '13', state: 'CONFIRMED', definition: { name: '本期库存' }, basis }];
      return { items, total: items.length, pageNum: 1, pageSize: 12 };
    }
    if (url.pathname.endsWith('/history')) {
      // 只有精确修订查询才会返回冻结内容。
      const detail =
        url.searchParams.get('revision') === '2'
          ? {
              content: {
                fieldRole: 'CATEGORY',
                timeZoneMode: 'LOCAL',
                unitRequirement: 'OPTIONAL',
                valueMappings: [{ code: '01', meaning: '可用', queryAliases: '正常' }],
              },
            }
          : null;
      return {
        items: [
          { kind: 'REVISION', id: '20', revision: 2, occurredAt: '2026-12-01T00:00:00Z', detail },
        ],
        pageNum: 1,
        pageSize: 10,
        total: 1,
      };
    }
    if (path.includes('/items/')) {
      // 编辑器使用当前字段的实际数据，不能通过切换查询重建草稿。
      // 已移除的目标仍有独立回看入口，但不在当前字段分页里。
      const removedId = String(rows.length + 1);
      const row = path.endsWith('/COLUMN/' + removedId)
        ? { name: 'original_id', target: { kind: 'COLUMN', targetId: removedId } }
        : rows.find((item) => path.endsWith('/' + item.target.targetId))!;
      return {
        target: row.target,
        displayName: row.name,
        state: isConfirmed(row.target.targetId) ? 'CONFIRMED' : 'DRAFT',
        version: confirmed ? 2 : 1,
        structureBasis: { objectRevisionId: '1', columnRevisionId: '2' },
        availability: 'AVAILABLE',
        impacts: [],
        gaps: [],
        actions: { canEdit: true, canConfirm: true, canSuggest: true },
      };
    }
    // 移除待办来自表详情，关键字不匹配时不能把它误认为字段搜索的命中项。
    const removed = {
      impactId: '4',
      kind: 'REMOVAL',
      target: { kind: 'COLUMN', targetId: String(rows.length + 1) },
      targetName: 'original_id',
    };
    return {
      qualifiedName: 'inventory',
      sourceName: '测试仓库',
      pendingImpacts: [removed],
      nextPendingTarget: rows.find((row) => !isConfirmed(row.target.targetId))?.target ?? null,
      tableEntry: { actions: { canSuggest: true }, target: { objectId: '1' } },
    };
  });
  const router = createMemoryRouter(
    [{ path: '/governance/:id', element: <GovernanceDetailPage /> }],
    {
      initialEntries: ['/governance/1?source=1' + (entry ? `&entry=${entry}&field=${entry}` : '')],
    },
  );
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={client}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return { router, client };
}

/**
 * 单列任务始终能回溯到确切来源与表，不能被误读成整表生成。
 */
it('单项生成展示数据源、表与当前字段', async () => {
  openColumns();
  fireEvent.click(await screen.findByRole('button', { name: '生成 AI 建议' }));
  const dialog = within(await screen.findByRole('dialog', { name: '生成字段解释建议' }));
  expect(dialog.getByRole('list', { name: '治理对象' })).toHaveTextContent(
    '数据源测试仓库表inventory字段sku_id',
  );
  expect(dialog.queryByRole('checkbox')).toBeNull();
});

/**
 * 带筛选的跨页批次只提交用户选定的字段。核对失效必须由用户再次确认。
 */
it('批量生成在搜索、返回与重新核对后保留选项，不自动重发', async () => {
  openColumns(
    '1',
    Array.from({ length: 13 }, (_, index) => 'sku_' + index),
  );
  const generate = vi.mocked(mutation).mockReset();
  generate.mockRejectedValue(new ApiError(409002, '核对依据已变化或失效'));
  fireEvent.click(await screen.findByRole('button', { name: '批量生成 AI 建议' }));
  const dialog = within(await screen.findByRole('dialog'));
  expect(dialog.getByRole('list', { name: '治理对象' })).toHaveTextContent(
    '数据源测试仓库表inventory',
  );
  expect(dialog.getByRole('button', { name: '核对范围' })).toBeDisabled();
  fireEvent.click(await dialog.findByRole('checkbox', { name: 'sku_0' }));
  fireEvent.change(dialog.getByRole('textbox', { name: '搜索当前表字段' }), {
    target: { value: 'sku_12' },
  });
  fireEvent.click(await dialog.findByRole('checkbox', { name: 'sku_12' }));
  fireEvent.click(dialog.getByRole('button', { name: '核对范围' }));
  expect(dialog.getByRole('list', { name: '选定字段' })).toHaveTextContent('sku_0sku_12');
  fireEvent.click(dialog.getByRole('button', { name: '返回选择' }));
  expect(await dialog.findByRole('checkbox', { name: 'sku_12' })).toBeChecked();
  fireEvent.click(dialog.getByRole('button', { name: '核对范围' }));
  await waitFor(() => expect(dialog.getByRole('button', { name: '生成建议' })).toBeEnabled());
  fireEvent.click(dialog.getByRole('button', { name: '生成建议' }));
  fireEvent.click(await dialog.findByRole('button', { name: '重新核对' }));
  await waitFor(() => expect(dialog.getByRole('button', { name: '生成建议' })).toBeEnabled());
  expect(generate).toHaveBeenCalledTimes(1);
  expect(generate.mock.calls[0][2]).toMatchObject({
    targets: [
      { kind: 'COLUMN', targetId: '1' },
      { kind: 'COLUMN', targetId: '13' },
    ],
    discoveryKinds: [],
  });
  fireEvent.click(dialog.getByRole('button', { name: '生成建议' }));
  await waitFor(() => expect(generate).toHaveBeenCalledTimes(2));
  expect(generate.mock.calls[1][2]).not.toEqual(generate.mock.calls[0][2]);
});

/**
 * 字段分组标题不能代替输入名称，逐项核对可见标签与实际表单控件的关联。
 */
it('字段编辑区的单行、多行和下拉控件均能从对应的中文标签定位', async () => {
  openColumns();
  await screen.findByRole('heading', { name: 'sku_id' });
  for (const label of [
    '业务名称',
    '字段别名（换行或分号分隔）',
    '业务含义',
    '取值说明',
    '单位要求',
    '单位',
    '格式',
    '空值含义',
    '空字符串含义',
    '零值含义',
    '业务时间',
    '业务时区',
    '使用口径',
    '使用注意事项',
    '敏感性与限制',
  ]) {
    // 直接核对浏览器的标签目标，避免同名的普通文本或占位符掩盖断开的关联。
    const target = screen.getByText<HTMLLabelElement>(label, { selector: 'label' }).control;
    expect(target).toHaveAccessibleName(label);
    expect(target).toHaveRole(label === '单位要求' ? 'combobox' : 'textbox');
  }

  // 逐项结果与当前条目的确认状态独立。
  fireEvent.click(screen.getByText('逐项核对'));
  expect(await screen.findByText('不适用')).toBeVisible();
  fireEvent.click(screen.getByText('逐项核对'));
  // 切换到标识时，空的计量项收起，已有业务说明不能被隐藏或清除。
  fireEvent.change(screen.getByRole('textbox', { name: '使用注意事项' }), {
    target: { value: '编号含前导零' },
  });
  fireEvent.mouseDown(screen.getByRole('combobox', { name: '字段角色' }));
  fireEvent.click(await screen.findByText('标识'));
  await waitFor(() => expect(screen.queryByRole('combobox', { name: '单位要求' })).toBeNull());
  expect(screen.getByRole('textbox', { name: '使用注意事项' })).toHaveValue('编号含前导零');
  fireEvent.click(screen.getByRole('button', { name: '显示其他项' }));
  // 编码行没有常驻标签，按当前行序号标明三个输入的用途。
  fireEvent.click(screen.getByRole('button', { name: '添加编码' }));
  for (const name of ['编码 1', '编码含义 1', '取值别名 1，用分号分隔']) {
    // 含义与别名不能只靠占位符区别。
    expect(screen.getByRole('textbox', { name })).toBeVisible();
  }
});

/**
 * 确认待处理字段后应停在原字段，下一项必须由用户主动打开。
 */
it.each([
  ['按编号进入', '1'],
  ['自动定位首项', ''],
])('%s后确认待处理字段仍由用户决定何时切换', async (_, entry) => {
  openColumns(entry);
  await screen.findByRole('heading', { name: 'sku_id' });
  const search = screen.getByLabelText('字段名或原注释');
  // 可见文案和语音操作使用同一名称。
  expect(search).toHaveAttribute('placeholder', '字段名或原注释');
  fireEvent.change(search, { target: { value: 'sku' } });
  fireEvent.click(screen.getByText('待处理'));
  const confirm = await screen.findByRole('button', { name: '确认治理' });
  fireEvent.click(confirm);
  await screen.findByText('治理已确认');
  const next = await screen.findByRole('button', { name: '下一待处理项' });
  expect(next).toBeVisible();
  expect(search).toHaveValue('sku');
  expect(screen.getByRole('heading', { name: 'sku_id' })).toBeVisible();
  expect(screen.queryByText('请选择字段')).toBeNull();
  fireEvent.click(next);
  expect(await screen.findByRole('heading', { name: 'region_id' })).toBeVisible();
});

/**
 * 唯一待处理字段在全部结果的第二页，确认后应同时恢复左侧选中项和右侧正文。
 */
it('确认 demo_21 后保留搜索并定位到全部字段的第二页', async () => {
  const names = Array.from({ length: 21 }, (_, index) => 'demo_' + (index + 1));
  openColumns('21', names, ['21']);
  const search = await screen.findByLabelText('字段名或原注释');
  fireEvent.change(search, { target: { value: 'demo_' } });
  fireEvent.click(screen.getByText('待处理'));
  fireEvent.click(await screen.findByRole('button', { name: 'demo_21' }));
  fireEvent.click(await screen.findByRole('button', { name: '确认治理' }));
  await screen.findByText('治理已确认');

  // 确认前只有一项，切回全部后必须命中第二页，不能只放开右侧编辑器。
  await waitFor(() => expect(screen.getByLabelText('字段上一页')).toBeEnabled());
  expect(screen.getByLabelText('字段下一页')).toBeDisabled();
  expect(screen.getByRole('radio', { name: '全部' })).toBeChecked();
  expect(search).toHaveValue('demo_');
  expect(screen.getByRole('button', { name: 'demo_21', current: true })).toBeVisible();
  expect(screen.getByRole('heading', { name: 'demo_21' })).toBeVisible();
  expect(screen.queryByText('请选择字段')).toBeNull();

  // 手动翻回第一页不应再被自动定位拉回；翻到第二页后恢复当前字段。
  fireEvent.click(screen.getByLabelText('字段上一页'));
  await screen.findByText('请选择字段');
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull();
  fireEvent.click(screen.getByLabelText('字段下一页'));
  await screen.findByRole('heading', { name: 'demo_21' });

  // 用户再次搜索时仍以新的命中范围决定是否开放编辑。
  fireEvent.change(search, { target: { value: '不存在字段XYZ' } });
  await screen.findByText('没有匹配的字段');
  expect(screen.queryByRole('heading', { name: 'demo_21' })).toBeNull();
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull();
});

/**
 * 用户主动前往下一项时只解除挡住目标的条件，后续输入仍按普通筛选处理。
 */
it.each(['store', 'id'])('下一待处理项按目标是否命中处理原搜索 %s', async (keyword) => {
  openColumns('2');
  const search = await screen.findByLabelText('字段名或原注释');
  fireEvent.change(search, { target: { value: keyword } });
  fireEvent.click(await screen.findByRole('button', { name: '下一待处理项' }));
  await screen.findByRole('heading', { name: 'sku_id' });
  expect(search).toHaveValue(keyword === 'store' ? '' : keyword);
  fireEvent.change(search, { target: { value: '无匹配' } });
  expect(await screen.findByText('没有匹配的字段')).toBeVisible();
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull();
});

/**
 * 拦截跳转前不提前修改搜索或状态，继续编辑保留原字段和草稿。
 */
it('取消前往下一项保留命中当前字段的搜索和输入', async () => {
  openColumns('2');
  const search = await screen.findByLabelText('字段名或原注释');
  fireEvent.change(search, { target: { value: 'store' } });
  const input = await screen.findByRole('textbox', { name: '业务名称' });
  fireEvent.change(input, { target: { value: '门店草稿' } });
  fireEvent.click(screen.getByRole('button', { name: '下一待处理项' }));
  fireEvent.click(await screen.findByText('继续编辑'));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(input).toHaveValue('门店草稿');
  expect(search).toHaveValue('store');
  expect(screen.getByRole('heading', { name: 'store_id' })).toBeVisible();
});

/**
 * 无结果时收起旧字段，清空后保留草稿；过滤期间换字段仍需确认放弃。
 */
it('字段搜索不暴露旧编辑器，也不丢失未提交输入', async () => {
  openColumns();
  const field = await screen.findByRole('textbox', { name: '业务名称' });
  fireEvent.change(field, { target: { value: '草稿商品' } });
  const search = screen.getByLabelText('字段名或原注释');
  fireEvent.change(search, { target: { value: '不存在字段XYZ' } });
  await screen.findByText('没有匹配的字段');
  expect(screen.queryByText('original_id')).toBeNull();
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull();
  expect(screen.queryByRole('button', { name: '确认治理' })).toBeNull();
  expect(field).not.toBeVisible();
  fireEvent.click(screen.getByText('清空条件'));
  expect(search).toHaveFocus();
  expect(await screen.findByText('original_id')).toBeVisible();
  expect(await screen.findByRole('textbox', { name: '业务名称' })).toHaveValue('草稿商品');

  // 只有显式点击另一个命中字段才发起条目切换。
  fireEvent.change(search, { target: { value: 'store' } });
  await screen.findByText('请选择字段');
  expect(screen.queryByText('original_id')).toBeNull();
  fireEvent.click(screen.getByText('store_id'));
  fireEvent.click(await screen.findByText('继续编辑'));
  await waitFor(() => expect(field).toBeVisible());
  expect(search).toHaveValue('');
  expect(field).toHaveValue('草稿商品');
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 状态筛选与搜索使用相同的匹配约束，切换后编辑对象以用户点选为准。
 */
it('状态筛选排除原字段后等待手选再开放操作', async () => {
  openColumns();
  await screen.findByRole('heading', { name: 'sku_id' });
  fireEvent.click(screen.getByText('已确认'));
  await screen.findByText('请选择字段');
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull();
  fireEvent.click(screen.getByText('store_id'));
  await screen.findByRole('heading', { name: 'store_id' });
  expect(screen.getByRole('button', { name: '保存草稿' })).toBeEnabled();
});

/**
 * 整表状态包含已移除字段、待核清和已核清记录，受限候选仅可看到状态。
 */
it('整表状态分组展示并从历史回读保留编码和已确认别名', async () => {
  openColumns();
  await screen.findByRole('heading', { name: 'sku_id' });
  fireEvent.click(screen.getByRole('tab', { name: '状态与依据' }));
  const pending = within(await screen.findByLabelText('待处理'));
  expect(pending.getByText('original_id')).toBeVisible();
  expect(pending.getByText('待确认移除')).toBeVisible();
  const restricted = pending.getByText('受限候选').closest('tr')!;
  expect(restricted.querySelector('button')).toBeNull();
  expect(within(screen.getByLabelText('已确认')).getByText('本期库存')).toBeVisible();
  expect(within(screen.getByLabelText('已拒绝')).getByText('错误连接')).toBeVisible();
  fireEvent.click(await screen.findByRole('button', { name: '第 2 版' }));
  const drawer = within(await screen.findByRole('dialog', { name: 'sku_id · 第 2 版' }));
  expect(await drawer.findByText('编码与含义')).toBeInTheDocument();
  expect(drawer.getByText('字段角色')).toBeInTheDocument();
  expect(await drawer.findByText('01 · 可用 · 正常')).toBeInTheDocument();
  expect(drawer.getByText('类别或状态')).toBeInTheDocument();
  expect(drawer.getByText('无时区')).toBeInTheDocument();
  expect(drawer.getByText('选填')).toBeInTheDocument();
  expect(mutation).not.toHaveBeenCalled();
});

afterEach(() => {
  vi.unstubAllGlobals();
});
const target = { kind: 'COLUMN', objectId: '1', targetId: '1' };
const partial = {
  requestId: 'batch',
  state: 'RUNNING',
  targets: [
    { requestId: 'a', state: 'SUCCEEDED', target, suggestion: { target } },
    { requestId: 'b', state: 'RUNNING', discoveryKind: 'RELATION' },
  ],
};

/** 保留现有页面的选项、权限和核对，只驱动真实的进度流监听器。 */
async function launchBatch() {
  const { router } = openColumns();
  let update!: () => void;
  let drop!: () => void;
  const disconnected = vi.fn();
  vi.stubGlobal(
    'EventSource',
    class {
      constructor() {
        drop = () => this.onerror?.();
      }
      onerror?: () => void;
      addEventListener(event: string, listener: () => void) {
        if (event === 'generation.updated') update = listener;
      }
      close = disconnected;
    },
  );
  const progress = vi.fn().mockResolvedValue(partial);
  const read = vi.mocked(api).getMockImplementation()!;
  vi.mocked(api).mockImplementation((url, options) =>
    url.endsWith('/generations/batch') ? progress(options) : read(url, options),
  );
  vi.mocked(mutation).mockReset().mockResolvedValue({ requestId: 'batch' });
  fireEvent.click(await screen.findByRole('button', { name: '批量生成 AI 建议' }));
  const modal = within(await screen.findByRole('dialog'));
  const press = async (name: string) => fireEvent.click(await modal.findByRole('button', { name }));
  await press('选取待处理字段');
  const field = await modal.findByRole('checkbox', { name: 'sku_id' });
  await waitFor(() => expect(field).toBeChecked());
  await press('清空字段');
  expect(field).not.toBeChecked();
  fireEvent.click(field);
  fireEvent.click(modal.getByRole('checkbox', { name: '发现关联候选' }));
  await press('核对范围');
  await waitFor(() => expect(modal.getByRole('button', { name: '生成建议' })).toBeEnabled());
  await press('生成建议');
  await modal.findByRole('button', { name: '查看建议' });
  return {
    router,
    modal,
    press,
    progress,
    disconnected,
    notify: () => update(),
    drop: () => drop(),
  };
}
it('批量任务部分成功后撤权，关闭订阅并撤下旧建议', async () => {
  const { progress, notify, modal, disconnected } = await launchBatch();
  progress.mockRejectedValue(new ApiError(403003, '当前任务无权查看'));
  act(notify);
  await modal.findByText('当前任务无权查看');
  expect(modal.queryByRole('button', { name: '查看建议' })).toBeNull();
  expect(modal.queryByText('sku_id')).toBeNull();
  expect(disconnected).toHaveBeenCalled();
  const reads = progress.mock.calls.length;
  act(notify);
  expect(progress).toHaveBeenCalledTimes(reads);
  expect(mutation).toHaveBeenCalledOnce();
});

it('进度流断开后回读原任务，部分失败只开放成功的关联候选', async () => {
  const { progress, notify, modal, drop, router, press } = await launchBatch();
  act(notify);
  await waitFor(() => expect(progress).toHaveBeenCalledTimes(2));
  progress.mockResolvedValue({
    ...partial,
    state: 'PARTIAL_FAILED',
    targets: [
      { requestId: 'a', state: 'FAILED', target, failureCode: 'NO_RESPONSE' },
      { requestId: 'b', state: 'SUCCEEDED', discoveryKind: 'RELATION' },
    ],
  });
  act(drop);
  await modal.findByText(/1 项生成未完成/);
  expect(modal.queryByRole('button', { name: '查看建议' })).toBeNull();
  expect(progress.mock.calls.at(-1)![0]).toMatchObject({ headers: { 'X-DataOcean-Poll': '1' } });
  await press('查看候选');
  await waitFor(() => expect(router.state.location.search).toContain('section=relations'));
  expect(mutation).toHaveBeenCalledOnce();
});

it('读取失败后从原批次重试，结束后新建批次不重发旧命令', async () => {
  const { progress, notify, modal, press } = await launchBatch();
  progress
    .mockRejectedValueOnce(new ApiError(503001, '暂不可用'))
    .mockResolvedValue({ ...partial, state: 'SUCCEEDED', targets: partial.targets.slice(0, 1) });
  act(notify);
  await press('重新读取');
  await press('新建批次');
  await modal.findByRole('checkbox', { name: 'sku_id' });
  expect(mutation).toHaveBeenCalledOnce();
});

/** 切回字段后恢复原定位；在状态页点击已确认候选保留页码和目标。 */
it('表字段来回切换与历史候选定位互不串用', async () => {
  const { router } = openColumns('3');
  await screen.findByRole('heading', { name: 'region_id' });
  fireEvent.click(screen.getByRole('tab', { name: '表说明' }));
  await waitFor(() => expect(router.state.location.search).toContain('section=table'));
  fireEvent.click(screen.getByRole('tab', { name: '字段' }));
  await screen.findByRole('heading', { name: 'region_id' });
  fireEvent.click(screen.getByRole('tab', { name: '状态与依据' }));
  const current = within(await screen.findByLabelText('已确认'));
  const row = (await current.findByText('本期库存')).closest('tr')!;
  fireEvent.click(within(row).getByRole('button', { name: '查看' }));
  await waitFor(() => expect(router.state.location.search).toContain('candidate=13'));
  expect(router.state.location.search).toContain('section=metrics');
  expect(router.state.location.search).toContain('candidatePage=1');
  // 路由更新后还要核对指标正文，避免详情渲染失败时仅凭地址判定成功。
  expect(await screen.findByRole('heading', { name: '本期库存' })).toBeVisible();
});

/** 异步定位不能覆盖用户随后选择的页签。 */
it('字段定位回执迟到时保留用户已经打开的关联页签', async () => {
  const { router } = openColumns('', ['code'], []);
  const read = vi.mocked(api).getMockImplementation()!;
  let finish!: (result: unknown) => void;
  const lookup = vi.fn(
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  vi.mocked(api).mockImplementation((path, options) =>
    path.endsWith('/columns?pageSize=1') ? lookup() : read(path, options),
  );
  await screen.findByRole('tab', { name: '表说明' });
  fireEvent.click(screen.getByRole('tab', { name: '字段' }));
  await waitFor(() => expect(lookup).toHaveBeenCalledOnce());
  fireEvent.click(screen.getByRole('tab', { name: '关联' }));
  await waitFor(() => expect(router.state.location.search).toContain('section=relations'));
  await act(async () => {
    finish({ items: [{ target }] });
  });
  expect(router.state.location.search).toContain('section=relations');
});

it('字段首项请求失败后可从表说明重试，只剩移除项时须明确选择', async () => {
  const { router } = openColumns('', ['code'], []);
  const read = vi.mocked(api).getMockImplementation()!;
  const lookup = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '读取字段失败'))
    .mockResolvedValue({ items: [] });
  vi.mocked(api).mockImplementation((path, options) => {
    if (path.endsWith('/columns?pageSize=1')) return lookup();
    if (path.includes('/columns?'))
      return Promise.resolve({ items: [], pageNum: 1, pageSize: 20, total: 0 });
    return read(path, options);
  });
  const fields = await screen.findByRole('tab', { name: '字段' });
  fireEvent.click(fields);
  await screen.findByText('服务暂时不可用，请稍后重试');
  expect(router.state.location.search).not.toContain('section=columns');
  fireEvent.click(fields);
  await screen.findByText('请选择字段');
  expect(screen.queryByRole('button', { name: '保存草稿' })).toBeNull();
  fireEvent.click(screen.getByText('original_id'));
  await waitFor(() => expect(router.state.location.search).toContain('entry=2'));
});
