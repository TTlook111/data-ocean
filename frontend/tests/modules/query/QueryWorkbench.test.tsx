import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { QueryWorkbench } from '../../../src/modules/query/QueryWorkbench';
import { QueryAnswer } from '../../../src/modules/query/QueryAnswer';
import { downloadChart, downloadResult } from '../../../src/modules/query/download';
import type {
  Explanation,
  QueryAccepted,
  QueryResult,
  Snapshot,
} from '../../../src/modules/query/types';
import { turnKey } from '../../../src/modules/query/workbenchRefresh';

vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

/**
 * 已结束、允许发起追问的测试轮次。
 */
function ended(id: string): Snapshot {
  return {
    id,
    question: id + '原问题',
    state: 'WAIT_EXPIRED',
    executionState: 'NOT_SUBMITTED',
    sourceId: '1',
    cancelRequested: false,
    clarification: null,
    supplement: null,
    result: null,
    evidence: null,
    sql: null,
    conversationId: id + '-conversation',
    runVersion: 1,
    explanation: null,
    answerRef: null,
    createdAt: '2026-11-22T01:00:00Z',
    updatedAt: '2026-11-22T01:00:00Z',
    executedAt: null,
  };
}

/**
 * 会话、路由及缓存是页面正常入口，每个测试拥有自己的缓存和身份。
 */
function mount(
  url = '/query?source=1&request=answer',
  permissionCodes = ['query.view', 'query.ask'],
) {
  const onBack = vi.fn();
  const onLogout = vi.fn();
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter(
    [
      {
        path: '/query',
        element: (
          <QueryWorkbench
            session={{
              userId: '7',
              username: 'fixture',
              displayName: '验收人',
              version: 1,
              mustChangePassword: false,
              permissionCodes,
              securityVersion: '1',
            }}
            department="运行组"
            onBack={onBack}
            onLogout={onLogout}
            loggingOut={false}
          />
        ),
      },
      // 空态入口使用真实路由跳转，目标页的业务组件由各自用例覆盖。
      { path: '/datasources', element: '数据源管理' },
      { path: '/my-access', element: '我的访问范围' },
      { path: '/login', element: '重新登录' },
    ],
    { initialEntries: [url] },
  );
  const view = render(
    <QueryClientProvider client={client}>
      {/* 关闭测试环境中没有结束事件的弹窗过渡动画。 */}
      <ConfigProvider theme={{ token: { motion: false } }}>
        <RouterProvider router={router} />
      </ConfigProvider>
    </QueryClientProvider>,
  );
  return { router, client, onBack, onLogout, ...view };
}

/** 使用非库存数据复用与实际接口一致的日期与数值形状。 */
const series: QueryResult = {
  columns: [
    { name: 'date', label: '日期' },
    { name: 'value', label: '净用电量' },
  ],
  rows: [
    ['2026-11-20', '0'],
    ['2026-11-22', '-1.25'],
  ],
  series: { start: '2026-11-20', end: '2026-11-22' },
  scope: '按电表读数核算。',
  unit: 'kWh',
  dataUpdatedAt: null,
  truncated: false,
};

/**
 * 抽掉 JSDOM 缺少的画布和浏览器下载，保留图表、文件内容和页面行为。
 */
function downloadBrowser() {
  const context = {
    fillRect: vi.fn(),
    fillText: vi.fn(),
    beginPath: vi.fn(),
    moveTo: vi.fn(),
    lineTo: vi.fn(),
    stroke: vi.fn(),
    arc: vi.fn(),
    fill: vi.fn(),
  };
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation(
    () => context as unknown as CanvasRenderingContext2D,
  );
  const png = new Blob(['image'], { type: 'image/png' });
  const toBlob = vi
    .spyOn(HTMLCanvasElement.prototype, 'toBlob')
    .mockImplementation((callback) => callback(png));
  const objectUrl = vi.fn((_: Blob) => 'blob:fixture');
  const OriginalUrl = URL;
  vi.stubGlobal(
    'URL',
    class extends OriginalUrl {
      static createObjectURL = objectUrl;
      static revokeObjectURL = vi.fn();
    },
  );
  const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
  return { context, objectUrl, click, toBlob };
}

/**
 * 将浏览器 Blob 按输出编码读取，校验真实下载载荷。
 */
function readBlob(blob: Blob) {
  return new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.addEventListener('load', () => resolve(String(reader.result)));
    reader.addEventListener('error', reject);
    reader.readAsText(blob);
  });
}

/**
 * 模拟浏览器缺少摘要 API，使用 Node 的 Web Crypto 实现覆盖真实异步计算。
 */
beforeEach(async () => {
  // 在测试运行时加载实现，应用编译仍按浏览器类型检查。
  const { webcrypto } = await vi.importActual<{
    /** 为测试提供浏览器兼容的摘要计算能力。 */
    webcrypto: Crypto;
  }>('node:crypto');
  vi.stubGlobal('crypto', webcrypto);
});

/**
 * 清理会话草稿与网络替身，防止不同来源共享测试状态。
 */
afterEach(() => {
  sessionStorage.clear();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

/**
 * 只检查浏览器是否收到离开提醒请求，原生确认框由浏览器决定是否展示。
 */
function needsLeaveConfirmation() {
  const event = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(event);
  return event.defaultPrevented;
}

/**
 * 在两处新问和历史追问间来回编辑，验证隐藏的草稿也受离开保护。
 */
it('草稿按来源和轮次隔离，返回新问恢复原文，再次新建需要确认', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    // 两个来源下都能新建问题，第一处另有可追问的历史。
    if (path === '/query/sources')
      return [
        { id: '1', name: '库存' },
        { id: '2', name: '订单' },
      ];
    if (path === '/query/requests/old') return ended('old');
    return [];
  });
  const { router, onLogout } = mount('/query?source=1');
  const input = await screen.findByLabelText('输入问题');
  await waitFor(() => expect(input).toBeEnabled());
  fireEvent.change(input, { target: { value: '   ' } });
  expect(needsLeaveConfirmation()).toBe(false);
  expect(screen.getByLabelText('发送问题')).toBeDisabled();
  fireEvent.change(input, { target: { value: '库存新问' } });
  await act(async () => router.navigate('/query?source=2'));
  expect(input).toHaveValue('');
  expect(needsLeaveConfirmation()).toBe(true);
  fireEvent.change(input, { target: { value: '订单新问' } });
  await act(async () => router.navigate('/query?source=1&request=old'));
  await screen.findByRole('region', { name: '当前轮次' });
  fireEvent.change(input, { target: { value: '历史追问' } });
  fireEvent.click(screen.getByText('新建问数'));
  await waitFor(() => expect(input).toHaveValue('库存新问'));
  fireEvent.click(screen.getByText('新建问数'));
  fireEvent.click(await screen.findByText('继续编辑'));
  expect(input).toHaveValue('库存新问');
  await waitFor(() => expect(screen.queryByText('继续编辑')).toBeNull());
  fireEvent.click(screen.getByText('新建问数'));
  fireEvent.click(await screen.findByText('放弃草稿'));
  await waitFor(() => expect(input).toHaveValue(''));
  // 即使当前输入为空，退出也会丢掉其他来源的草稿。
  fireEvent.click(screen.getByRole('button', { name: /用户菜单/ }));
  fireEvent.click(await screen.findByText('退出登录'));
  fireEvent.click(await screen.findByText('继续编辑'));
  expect(onLogout).not.toHaveBeenCalled();
  await waitFor(() => expect(screen.queryByText('继续编辑')).toBeNull());
  await act(async () => router.navigate('/query?source=2'));
  expect(input).toHaveValue('订单新问');
  await act(async () => router.navigate('/query?source=1&request=old'));
  expect(input).toHaveValue('历史追问');
  expect(JSON.stringify([localStorage, sessionStorage])).not.toContain('历史追问');

  // 后台入口和浏览器后退均由同一路由保护，取消后可继续编辑。
  await act(async () => router.navigate('/my-access'));
  fireEvent.click(await screen.findByText('继续编辑'));
  expect(input).toHaveValue('历史追问');
  await waitFor(() => expect(screen.queryByText('继续编辑')).toBeNull());
  await act(async () => router.navigate('/my-access'));
  fireEvent.click(await screen.findByText('放弃并离开'));
  await screen.findByText('我的访问范围');
  expect(needsLeaveConfirmation()).toBe(false);
});

/**
 * 失效登录不能被草稿拦下，也不能让旧账号的确认操作留到下一次登录。
 */
it('登录失效时关闭草稿确认并解除离开提醒', async () => {
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/query/sources' ? [{ id: '1', name: '库存' }] : [],
  );
  const { router } = mount('/query?source=1');
  const input = await screen.findByLabelText('输入问题');
  await waitFor(() => expect(input).toBeEnabled());
  fireEvent.change(input, { target: { value: '未发送的问题' } });
  fireEvent.click(screen.getByText('新建问数'));
  await screen.findByText('放弃草稿');
  await act(async () => router.navigate('/login', { replace: true }));
  await screen.findByText('重新登录');
  expect(screen.queryByText('放弃草稿')).toBeNull();
  expect(needsLeaveConfirmation()).toBe(false);
});

/**
 * 未取得回执时仍能看到完整原文，确认受理后返回原位置不应重复发送。
 */
it('字数与输入上限一致，核实原提交成功后清理对应草稿', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    // 模拟服务端已经受理但首次响应丢失。
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path === '/query/requests') throw new Error('提交回执丢失');
    if (path.startsWith('/query/requests/receipt?')) return { id: 'done' };
    if (path === '/query/requests/done') return ended('done');
    return [];
  });
  const { router } = mount('/query?source=1');
  const input = await screen.findByLabelText('输入问题');
  await waitFor(() => expect(input).toBeEnabled());
  expect(input).toHaveAttribute('maxlength', '600');
  expect(screen.queryByText('0 / 600')).toBeNull();
  fireEvent.change(input, { target: { value: '查'.repeat(328) } });
  expect(input).toHaveAccessibleDescription('328 / 600');
  fireEvent.change(input, { target: { value: '查'.repeat(539) } });
  expect(screen.getByText('539 / 600')).toHaveAttribute('data-warning', 'false');
  fireEvent.change(input, { target: { value: '查'.repeat(540) } });
  expect(screen.getByText('540 / 600')).toHaveAttribute('data-warning', 'true');
  const question = '查'.repeat(600);
  fireEvent.change(input, { target: { value: question } });
  expect(screen.getByText('600 / 600')).toBeVisible();
  fireEvent.keyDown(input, { key: 'Enter' });
  await screen.findByText('提交回执丢失');
  expect(input).toHaveValue(question);
  expect(needsLeaveConfirmation()).toBe(true);
  fireEvent.click(screen.getByText('核实原提交'));
  await screen.findByRole('region', { name: '当前轮次' });
  await act(async () => router.navigate(-1));
  expect(input).toHaveValue('');
  expect(needsLeaveConfirmation()).toBe(false);
});

/**
 * 个人来源为空后按权限和管理列表总数给出唯一去向，普通用户不读取管理数据。
 */
it.each([
  {
    rights: ['sources.view', 'sources.create', 'my-access.view'],
    total: 0,
    check: true,
    to: '/datasources',
  },
  {
    rights: ['sources.view', 'sources.create', 'my-access.view'],
    total: 2,
    check: true,
    to: '/my-access',
  },
  { rights: ['sources.view', 'my-access.view'], total: 0, check: false, to: '/my-access' },
  { rights: ['my-access.view'], total: 0, check: false, to: '/my-access' },
  { rights: [], total: 0, check: false, to: '' },
])('无源空态按 $rights 和接入总数 $total 分流', async ({ rights, total, check, to }) => {
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/datasources?pageSize=1' ? { total } : [],
  );
  const { router } = mount('/query', ['query.view', ...rights]);
  await screen.findByText('当前没有可用的数据源。');
  const transcript = within(screen.getByRole('region', { name: '当前问数' }));
  expect(screen.queryByRole('textbox', { name: '输入问题' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '发送问题' })).not.toBeInTheDocument();
  if (to) {
    // 可办理时只提供一个入口，点击后进入其已有页面。
    const name = to === '/datasources' ? '前往数据源管理' : '查看我的访问范围';
    const button = await transcript.findByRole('button', { name });
    expect(transcript.getAllByRole('button')).toHaveLength(1);
    fireEvent.click(button);
    await waitFor(() => expect(router.state.location.pathname).toBe(to));
  } else {
    // 没有适用入口的用户只看到联系管理员的提示。
    expect(await transcript.findByText('请联系管理员确认你的数据访问范围。')).toBeVisible();
    expect(transcript.queryByRole('button')).not.toBeInTheDocument();
  }
  expect(vi.mocked(api).mock.calls.some(([path]) => path === '/datasources?pageSize=1')).toBe(
    check,
  );
});

/**
 * 核对接入失败不能冒充全站零数据；重试读到管理权限已收回时改用个人入口。
 */
it('无源空态允许重试接入核对并尊重服务端拒绝', async () => {
  const registry = vi
    .fn()
    .mockRejectedValueOnce(new Error('连接暂不可用'))
    .mockRejectedValueOnce(new ApiError(403003, '权限不足'));
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/datasources?pageSize=1' ? registry() : [],
  );
  mount('/query', ['query.view', 'sources.view', 'sources.create', 'my-access.view']);
  fireEvent.click(await screen.findByRole('button', { name: '重试核对接入情况' }));
  expect(await screen.findByRole('button', { name: '查看我的访问范围' })).toBeVisible();
  expect(screen.queryByText('前往数据源管理')).not.toBeInTheDocument();
  expect(registry).toHaveBeenCalledTimes(2);
});

/**
 * 来源读取失败时保留重试。空列表随后恢复为可用来源时，在原位恢复提问。
 */
it('无源空态只在读取成功且列表为空时收起输入区', async () => {
  vi.mocked(api).mockRejectedValueOnce(new Error('暂时无法连接')).mockResolvedValue([]);
  const { client } = mount('/query');
  const retry = await screen.findByRole('button', { name: '重新读取' });
  expect(
    within(screen.getByRole('alert')).getByRole('heading', { name: '暂时无法核对数据源' }),
  ).toBeVisible();
  expect(screen.getByRole('textbox', { name: '输入问题' })).toBeDisabled();
  fireEvent.click(retry);
  await screen.findByText('当前没有可用的数据源。');
  expect(screen.queryByRole('button', { name: '发送问题' })).not.toBeInTheDocument();
  act(() => {
    // 模拟现有来源刷新读回刚取得访问资格的数据源。
    client.setQueryData(['workbench-sources', '7'], [{ id: '1', name: '库存', askBlockedCode: 0 }]);
  });
  await waitFor(() => expect(screen.getByRole('textbox', { name: '输入问题' })).toBeEnabled());
});

/**
 * 仅回看来源可以打开旧会话，界面在提交前给出原因并保留切换入口。
 */
it('仅回看来源保留历史并提前关闭提问入口', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') {
      // 库存来源有输出规则，缺少该规则需要的模型。
      return [
        {
          id: '1',
          name: '库存',
          askBlockedCode: 409406,
          askBlockedReason: '输出含义识别节点暂无可用模型',
        },
        { id: '2', name: '物流', askBlockedCode: 0 },
      ];
    }
    if (path === '/query/requests/answer') {
      // 历史轮次仍通过原来的接口读取。
      return ended('answer');
    }
    return [];
  });
  const { router } = mount();

  const transcript = screen.getByRole('region', { name: '当前问数' });
  expect(await within(transcript).findByText('answer原问题')).toBeVisible();
  expect(screen.getByText('输出含义识别节点暂无可用模型')).toBeVisible();
  expect(screen.getByRole('textbox', { name: '输入问题' })).toBeDisabled();
  expect(screen.getByRole('button', { name: '新建问数' })).toBeDisabled();
  expect(screen.queryByRole('button', { name: '重新查询' })).not.toBeInTheDocument();
  expect(api).not.toHaveBeenCalledWith('/query/requests', expect.anything());

  fireEvent.click(screen.getByRole('button', { name: '切换数据源' }));
  const picker = screen.getByRole('combobox', { name: '数据源' });
  expect(picker).toHaveAttribute('aria-expanded', 'true');
  expect(await screen.findByText('可问数')).toBeInTheDocument();
  expect(screen.getByText('仅回看历史')).toBeInTheDocument();
  fireEvent.click(screen.getByText('物流'));
  await waitFor(() => expect(router.state.location.search).toBe('?source=2'));
  expect(screen.queryByText('输出含义识别节点暂无可用模型')).not.toBeInTheDocument();
  expect(screen.getByRole('textbox', { name: '输入问题' })).toBeEnabled();
});

/**
 * 配置阻断使用来源自己的安全原因，暂不可提问时仍能回看原轮。
 */
it('显示实际必需模型阻断原因并保留授权历史', async () => {
  const reason = '问数服务暂不可用，SQL 生成节点暂无可用模型。';
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') {
      // 已准入来源缺少必需模型，仍出现在历史来源分组。
      return [{ id: '1', name: '库存', askBlockedCode: 409406, askBlockedReason: reason }];
    }
    if (path === '/query/requests/answer') return ended('answer');
    return [];
  });
  mount('/query?source=1&request=answer');
  expect(await screen.findByText(reason)).toBeVisible();
  expect(screen.getByRole('textbox', { name: '输入问题' })).toBeDisabled();
  expect(screen.getByRole('button', { name: '发送问题' })).toBeDisabled();
  expect(vi.mocked(api)).toHaveBeenCalledWith('/query/requests/answer', {
    signal: expect.any(AbortSignal),
  });
});

/**
 * 已接收的等候轮次继续使用原节点快照，不受新问题配置提示阻断。
 */
it('新问题模型配置变化后仍能提交原轮澄清', async () => {
  const reason = '问数服务暂不可用，SQL 生成节点暂无可用模型。';
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === '/query/sources') {
      // 当前配置不再允许新问题，历史上已领取的轮次仍然等用户补充。
      return [{ id: '1', name: '库存', askBlockedCode: 409406, askBlockedReason: reason }];
    }
    if (path === '/query/requests/answer') {
      // 同一轮需要补充一个未确定条件。
      return { ...ended('answer'), state: 'WAITING', clarification: '哪一个车间？' };
    }
    if (path === '/query/requests/answer/clarifications' && options?.method === 'POST') {
      return { id: 'answer' };
    }
    return [];
  });
  mount('/query?source=1&request=answer');
  const input = await screen.findByRole('textbox', { name: '补充条件' });
  expect(input).toBeEnabled();
  expect(screen.queryByText(reason)).not.toBeInTheDocument();
  fireEvent.change(input, { target: { value: '一号车间' } });
  fireEvent.click(screen.getByRole('button', { name: '发送问题' }));
  await waitFor(() =>
    expect(vi.mocked(api)).toHaveBeenCalledWith(
      '/query/requests/answer/clarifications',
      expect.objectContaining({ method: 'POST', body: { answer: '一号车间' } }),
    ),
  );
});

/**
 * 首次优先选择可问数来源，刷新资格时保留已选上下文。
 */
it('首次选择可问数来源并在资格变化时保留草稿', async () => {
  const historyOnly = { id: '1', name: '库存', askBlockedCode: 409406 };
  const enabled = { id: '2', name: '物流', askBlockedCode: 0 };
  vi.mocked(api).mockImplementation(async (path) => {
    // 后端可先返回仅回看来源，默认入口仍优先可问数项。
    return path === '/query/sources' ? [historyOnly, enabled] : [];
  });
  const { router, client } = mount('/query');
  await waitFor(() => expect(router.state.location.search).toBe('?source=2'));
  const input = screen.getByRole('textbox', { name: '输入问题' });
  fireEvent.change(input, { target: { value: '查物流状态' } });
  await act(() => {
    // 模拟该来源的配置变化，页面仍停留在原来的来源。
    client.setQueryData(
      ['workbench-sources', '7'],
      [historyOnly, { ...enabled, askBlockedCode: 409405 }],
    );
  });
  expect(await screen.findByText('问数服务暂不可用')).toBeVisible();
  expect(router.state.location.search).toBe('?source=2');
  expect(input).toHaveValue('查物流状态');
  expect(input).toBeDisabled();
});

/**
 * 提交反馈说明实际阻断原因，来源操作只在对应配置拒绝时出现。
 */
it.each([
  [409406, '输出含义识别节点暂无可用模型', '请联系管理员检查问数服务与模型配置。'],
  [409405, '问数服务暂不可用', '请联系管理员检查问数服务与模型配置。'],
])('输入框旁按业务码 %s 显示原因并保留草稿', async (code, title, description) => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') {
      // 两个来源都允许当前账号查看历史。
      return [
        { id: '1', name: '库存' },
        { id: '2', name: '物流' },
      ];
    }
    if (path === '/query/requests') {
      // 同样的提交入口可以返回两种独立原因。
      throw new ApiError(code, title);
    }
    return [];
  });
  const { router } = mount('/query?source=1');
  const input = await screen.findByRole('textbox', { name: '输入问题' });
  await waitFor(() => expect(input).toBeEnabled());
  fireEvent.change(input, { target: { value: '查实时库存' } });
  fireEvent.click(screen.getByRole('button', { name: '发送问题' }));

  const alert = await screen.findByRole('alert');
  expect(within(alert).getByText(title)).toBeVisible();
  expect(within(alert).getByText(description)).toBeVisible();
  expect(input).toHaveValue('查实时库存');
  expect(input).toHaveAccessibleDescription(expect.stringContaining(title));
  const switchSource = within(alert).queryByRole('button', { name: '切换数据源' });
  if (code === 409406) {
    // 打开既有选择器时，由用户决定下一来源，原问题仍在当前上下文。
    expect(switchSource).toBeVisible();
    fireEvent.click(switchSource!);
    const picker = screen.getByRole('combobox', { name: '数据源' });
    expect(picker).toHaveFocus();
    expect(picker).toHaveAttribute('aria-expanded', 'true');
    expect(input).toHaveValue('查实时库存');
  } else {
    // 服务配置异常不指向数据源切换。
    expect(switchSource).not.toBeInTheDocument();
  }
  await act(() => router.navigate('/query?source=2'));
  expect(screen.queryByRole('alert')).not.toBeInTheDocument();
});

/**
 * 同名对话在最近列表和搜索结果中都能按上海时间辨认，定位仍依赖会话及轮次编号。
 */
it('同名对话显示更新时间，键盘可读完整时间并独立选中原会话', async () => {
  // 上海已过午夜，UTC 仍在前一日，同时覆盖同一分钟、同年和跨年。
  vi.setSystemTime(new Date('2026-02-02T16:40:00Z'));
  const title = '本月各门店的销售额分别是多少？请按销售额从高到低排序';
  const rows = [
    '2026-02-02T16:35:00Z',
    '2026-02-02T16:08:52Z',
    '2026-02-02T16:08:01Z',
    '2026-02-02T15:59:03.230Z',
    '2026-02-02T15:59:03.010Z',
    '2026-02-01T14:10:00Z',
    '2025-12-31T14:10:00Z',
  ].map((updatedAt, index) => ({
    id: 'q' + index + '-conversation',
    latestRequestId: 'q' + index,
    title,
    updatedAt,
  }));
  vi.mocked(api).mockImplementation(async (path) => {
    // 两种导航共用同一批会话，每次打开只回读所选轮次。
    if (path === '/query/sources') return [{ id: '1', name: '销售' }];
    if (path.startsWith('/query/conversations?')) return rows;
    if (path.startsWith('/query/conversations/search?'))
      return { items: rows, total: rows.length, pageNum: 1, pageSize: 40 };
    if (path.startsWith('/query/requests/')) return ended(path.split('/').at(-1)!);
    return [];
  });
  try {
    // 先在最近对话用键盘核对长标题与秒，再用搜索结果打开不同会话。
    const { router } = mount('/query?source=1');
    const recent = within(await screen.findByRole('navigation', { name: '最近的问数' }));
    const buttons = await recent.findAllByRole('button', { name: title });
    expect(buttons.map((button) => button.querySelector('time')?.textContent)).toEqual([
      '00:35',
      '00:08:52',
      '00:08:01',
      '02-02 23:59:03',
      '02-02 23:59:03',
      '02-01 22:10',
      '2025-12-31 22:10',
    ]);
    expect(buttons[3]).toHaveTextContent('23:59:03 · 1/2');
    expect(buttons[4]).toHaveAccessibleDescription('更新于 2026-02-02 23:59:03 · 2/2');
    expect(recent.getByText('今天').parentElement).toContainElement(buttons[0]);
    expect(recent.getByText('最近').parentElement).toContainElement(buttons[3]);
    expect(buttons[0]).toHaveAccessibleDescription('更新于 2026-02-03 00:35:00');
    fireEvent.focus(buttons[0]);
    const detail = await screen.findByRole('tooltip');
    expect(detail).toHaveTextContent(title);
    expect(detail).toHaveTextContent('2026-02-03 00:35:00');
    fireEvent.blur(buttons[0]);
    fireEvent.click(buttons[1]);
    await screen.findByText('q1原问题');
    expect(buttons[1]).toHaveAttribute('aria-current', 'page');

    fireEvent.click(screen.getByText('搜索对话'));
    fireEvent.change(screen.getByLabelText('按问题搜索'), { target: { value: '销售额' } });
    const results = within(await screen.findByRole('navigation', { name: '对话搜索结果' }));
    const matches = await results.findAllByRole('button', { name: title });
    expect(matches).toHaveLength(rows.length);
    expect(matches[2]).toHaveTextContent('00:08:01');
    fireEvent.click(matches[2]);
    await screen.findByText('q2原问题');
    expect(router.state.location.search).toBe('?source=1&request=q2&conversation=q2-conversation');
    expect(matches[2]).toHaveAttribute('aria-current', 'page');
    expect(matches[1]).not.toHaveAttribute('aria-current');
    expect(vi.mocked(api).mock.calls.some(([, options]) => options?.method === 'POST')).toBe(false);
  } finally {
    // 时间固定仅用于本例的跨日判断。
    vi.useRealTimers();
  }
});

/**
 * 近期窗口之外的会话按来源检索，下一页和无匹配不能混用上一组搜索结果。
 */
it('对话搜索找到第 40、41 条并能清空无匹配的搜索', async () => {
  const rows = Array.from({ length: 41 }, (_, index) => ({
    id: 'c' + index,
    latestRequestId: 'q' + index,
    title: index === 40 ? '旧仓盘点唯一词' : '盘点第' + (index + 1) + '条',
    updatedAt: '2026-11-10',
  }));
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '物流' }];
    if (path.startsWith('/query/conversations?')) return rows.slice(0, 40);
    if (path.startsWith('/query/conversations/search?')) {
      // 服务端先按标题匹配，再返回实际分页。
      const query = new URLSearchParams(path.split('?')[1]);
      const pageNum = Number(query.get('pageNum'));
      const matches = rows.filter((row) => row.title.includes(query.get('keyword')!));
      return {
        items: matches.slice((pageNum - 1) * 40, pageNum * 40),
        total: matches.length,
        pageNum,
        pageSize: 40,
      };
    }
    throw new Error(path);
  });
  mount('/query?source=1');
  expect(await screen.findByText('盘点第40条')).toBeVisible();
  expect(screen.queryByText('旧仓盘点唯一词')).toBeNull();
  fireEvent.click(screen.getByText('搜索对话'));
  const input = screen.getByLabelText('按问题搜索');
  fireEvent.change(input, { target: { value: '旧仓' } });
  expect(await screen.findByText('旧仓盘点唯一词')).toBeVisible();
  expect(screen.queryByText('盘点第40条')).toBeNull();
  fireEvent.change(input, { target: { value: '盘点' } });
  fireEvent.click(await screen.findByText('加载更多对话'));
  expect(await screen.findByText('旧仓盘点唯一词')).toBeVisible();
  expect(screen.getByText('盘点第40条')).toBeVisible();
  fireEvent.change(input, { target: { value: '找不到' } });
  expect(await screen.findByText('未找到匹配的对话')).toBeVisible();
  expect(screen.queryByText('旧仓盘点唯一词')).toBeNull();
  fireEvent.click(screen.getByText('搜索对话'));
  expect(screen.getByText('盘点第40条')).toBeVisible();
});

/**
 * 分类排行在原表格与柱图间切换时重新核权，保留原排序、精度、零与缺值。
 */
it('分类柱状图只用同轮交付的数据并在切换与导出时重新核权', async () => {
  const { objectUrl, context } = downloadBrowser();
  const result: QueryResult = {
    ...series,
    series: null,
    columns: [
      { name: 'dimension', label: '类目' },
      { name: 'value', label: '销量' },
    ],
    unit: '件',
    rows: [
      ['茶饮', '20.2500'],
      ['咖啡', '0'],
      ['乳品', null],
      ['果汁', '-2'],
    ],
  };
  let reads = 0;
  let revoked = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '零售' }];
    if (path === '/query/requests/answer') {
      // 每次回看或导出按当前读取权限返回同一份快照。
      reads++;
      if (revoked) throw new ApiError(403003, '不可读取');
      return { ...ended('answer'), state: 'RESULT_DELIVERED', result };
    }
    return [];
  });
  mount();
  expect(await screen.findByRole('cell', { name: '20.2500' })).toBeVisible();
  const before = reads;
  fireEvent.click(screen.getByText('柱状图'));
  const chart = await screen.findByRole('list', { name: '类目 · 销量（件）' });
  expect(reads).toBeGreaterThan(before);
  expect(
    within(chart)
      .getAllByRole('listitem')
      .map((item) => item.textContent),
  ).toEqual(['茶饮20.2500', '咖啡0', '乳品空值', '果汁-2']);
  fireEvent.click(screen.getByRole('button', { name: '导出图表' }));
  await waitFor(() => expect(objectUrl).toHaveBeenCalledTimes(1));
  expect(context.fillText).toHaveBeenCalledWith(
    '20.2500',
    expect.any(Number),
    expect.any(Number),
    expect.any(Number),
  );
  expect(objectUrl.mock.calls[0][0].type).toBe('image/png');
  fireEvent.click(screen.getByText('表格'));
  expect(await screen.findByRole('cell', { name: '空值' })).toBeVisible();
  revoked = true;
  fireEvent.click(screen.getByText('柱状图'));
  await waitFor(() => expect(screen.queryByRole('cell', { name: '20.2500' })).toBeNull());
  expect(screen.queryByText('柱状图')).toBeNull();
});

/**
 * 问数工作台能浏览相邻轮次，并以不同业务单位切换和下载结果。
 */
it('浏览两轮能耗历史并下载核对过权限的 CSV 与图表', async () => {
  const { objectUrl, context } = downloadBrowser();
  const oldRating = '/query/requests/old/answers/1/rating';
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === oldRating) {
      // 只有与该历史回答交互后，页面才读取本轮的评价。
      return { rating: 'NONE', version: null, reason: null, queueState: 'NONE', issueId: null };
    }
    if (path === '/query/sources')
      return [
        { id: '1', name: '能耗' },
        { id: '2', name: '物流' },
      ];
    if (path.startsWith('/query/conversations/search?')) {
      // 搜索复用服务端匹配的会话摘要。
      return {
        items: [
          {
            id: 'answer-conversation',
            title: '能耗历史',
            latestRequestId: 'answer',
            updatedAt: '2026-11-11',
          },
        ],
        total: 1,
        pageNum: 1,
        pageSize: 40,
      };
    }
    if (path.startsWith('/query/conversations?')) {
      return [
        {
          id: 'answer-conversation',
          title: '能耗历史',
          latestRequestId: 'answer',
          updatedAt: new Date().toISOString(),
        },
        { id: 'other', title: '其他历史', latestRequestId: 'other', updatedAt: '2026-11-11' },
      ];
    }
    if (path.startsWith('/query/conversations/')) {
      return [
        { id: 'next', question: '下一轮' },
        { id: 'answer', question: '当前轮' },
        { id: 'old', question: '上一轮' },
      ];
    }
    const id = path.split('/').at(-1)!;
    return {
      ...ended(id),
      question: id === 'next' ? '下一轮' : id === 'old' ? '上一轮' : '当前轮',
      conversationId: 'answer-conversation',
      result: series,
      state: 'RESULT_DELIVERED',
      answerRef: id === 'old' ? { answerId: id, answerRevision: 1 } : null,
    };
  });
  const { router } = mount();
  const result = within(await screen.findByRole('region', { name: '当前轮次' })).getByRole(
    'article',
    { name: '查询结果' },
  );
  expect(within(result).queryByAltText('')).not.toBeInTheDocument();
  expect(within(result).getByRole('img', { name: '净用电量趋势图' })).toBeVisible();
  expect(context.fillText).toHaveBeenCalledWith(
    '净用电量（kWh）',
    expect.any(Number),
    expect.any(Number),
    expect.any(Number),
  );
  fireEvent.click(within(result).getByText('表格'));
  expect(within(result).getByRole('cell', { name: '-1.25' })).toBeVisible();
  expect(within(result).getByRole('cell', { name: '—' })).toBeVisible();
  fireEvent.click(within(result).getByRole('button', { name: '导出 CSV' }));
  fireEvent.click(within(result).getByRole('button', { name: '导出图表' }));
  await waitFor(() => expect(objectUrl).toHaveBeenCalledTimes(2));
  expect(await readBlob(objectUrl.mock.calls[0][0])).toContain('"2026-11-21",""');
  expect(objectUrl.mock.calls[1][0].type).toBe('image/png');
  // 历史工具保留键盘入口，首次聚焦后才读取原轮次的评价。
  const older = within((await screen.findByRole('button', { name: '上一轮' })).closest('section')!);
  expect(older.queryByAltText('')).not.toBeInTheDocument();
  expect(older.getByRole('img', { name: '净用电量趋势图' })).toBeVisible();
  expect(older.queryByRole('button', { name: '更多操作' })).not.toBeInTheDocument();
  expect(vi.mocked(api)).not.toHaveBeenCalledWith(oldRating);
  fireEvent.focus(older.getByRole('button', { name: '查询依据' }));
  expect(await older.findByRole('button', { name: '点赞' })).toBeInTheDocument();
  expect(vi.mocked(api)).toHaveBeenCalledWith(oldRating);
  const beforeExport = vi.mocked(api).mock.calls.length;
  fireEvent.click(older.getByRole('button', { name: '导出 CSV' }));
  await waitFor(() => expect(objectUrl).toHaveBeenCalledTimes(3));
  expect(
    vi
      .mocked(api)
      .mock.calls.slice(beforeExport)
      .map(([path]) => path),
  ).toContain('/query/requests/old');
  fireEvent.click(screen.getByRole('button', { name: '搜索对话' }));
  fireEvent.change(screen.getByRole('textbox', { name: '按问题搜索' }), {
    target: { value: '能耗' },
  });
  expect(screen.queryByRole('button', { name: '其他历史' })).not.toBeInTheDocument();
  fireEvent.click(await screen.findByRole('button', { name: '下一轮' }));
  expect(router.state.location.search).toBe(
    '?source=1&request=next&conversation=answer-conversation',
  );
  fireEvent.click(screen.getByRole('button', { name: '新建问数' }));
  expect(router.state.location.search).toBe('?source=1');
});

/**
 * 历史详情按原轮次读取，并与当前结果保持同一个顺序。
 */
it('同一对话按原顺序显示历史问答，并分别处理已过期和失权的轮次', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path === '/query/conversations/stock/requests') {
      // 接口返回倒序的轮次摘要，页面要还原正序。
      return [
        { id: 'answer', question: '本轮问题' },
        { id: 'restricted', question: '受限旧问题' },
        { id: 'expired', question: '已过期问题' },
        { id: 'old', question: '历史问题' },
      ];
    }
    const id = path.split('/').at(-1)!;
    if (id === 'restricted') throw new ApiError(403003, '已撤权');
    const questions: Record<string, string> = {
      answer: '本轮问题',
      expired: '已过期问题',
      old: '历史问题',
    };
    return {
      ...ended(id),
      conversationId: 'stock',
      question: questions[id],
      clarification: id === 'old' ? '哪个仓库？' : null,
      supplement: id === 'old' ? '华东仓' : null,
      state: 'RESULT_DELIVERED',
      result:
        id === 'expired'
          ? null
          : {
              ...series,
              columns: [{ name: 'value', label: id === 'old' ? '历史可售库存' : '本轮可售库存' }],
              rows: [[id === 'old' ? '155' : '85']],
              unit: '箱',
              series: null,
            },
    };
  });
  mount();
  expect(await screen.findByRole('heading', { name: /历史可售库存.*155/ })).toBeVisible();
  expect(await screen.findByText('哪个仓库？')).toBeVisible();
  expect(screen.getByText('华东仓')).toBeVisible();
  expect(await screen.findByText('本次结果已超过保留期。')).toBeVisible();
  expect(await screen.findByText('当前权限不足，无法读取该轮问数。')).toBeVisible();
  expect(screen.queryByText('受限旧问题')).not.toBeInTheDocument();
  expect(screen.getAllByRole('heading', { level: 2 }).map((node) => node.textContent)).toEqual([
    '本次查询的历史可售库存为 155 箱。',
    '本次查询的本轮可售库存为 85 箱。',
  ]);
  expect(vi.mocked(api).mock.calls.some(([, options]) => options?.method === 'POST')).toBe(false);
});

/**
 * 长会话分批读取，新增轮次放回原时间顺序。
 */
it('长会话先读取相邻轮次，再把更早记录补到正文上方', async () => {
  const summaries = ['answer', 'seven', 'six', 'five', 'four', 'three', 'two', 'one'];
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path === '/query/conversations/stock/requests') {
      // 整个摘要可查，较长的正文在请求下一批时才读取。
      return summaries.map((id) => ({ id, question: id + '原问题' }));
    }
    return { ...ended(path.split('/').at(-1)!), conversationId: 'stock' };
  });
  mount();
  await screen.findByRole('button', { name: 'seven原问题' });
  expect(vi.mocked(api).mock.calls.some(([path]) => path === '/query/requests/one')).toBe(false);
  expect(screen.queryByRole('button', { name: 'one原问题' })).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '查看更早问答' }));
  await screen.findByRole('button', { name: 'one原问题' });
  const history = screen.getAllByRole('region', { name: '历史问答' });
  expect(history.map((turn) => within(turn).getByRole('button').textContent)).toEqual(
    summaries
      .slice(1)
      .reverse()
      .map((id) => id + '原问题'),
  );
});

/**
 * 导出继续使用已核权的结果，导入不再出现在问数页面。
 */
it('保留结果导出和输入框，CSV 公式文本安全写入文件', async () => {
  const { objectUrl, toBlob } = downloadBrowser();
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '物流' }];
    if (path.startsWith('/query/conversations')) return [];
    return {
      ...ended('answer'),
      state: 'RESULT_DELIVERED',
      result: { ...series, columns: [series.columns[0], { name: 'value', label: '=妥投量' }] },
    };
  });
  const { container } = mount();
  const result = await screen.findByRole('article', { name: '查询结果' });
  expect(container.querySelector('input[type=file]')).toBeNull();
  expect(screen.queryByRole('button', { name: '导入 CSV' })).not.toBeInTheDocument();
  expect(screen.getByRole('textbox', { name: '输入问题' })).toBeEnabled();
  fireEvent.click(within(result).getByRole('button', { name: '导出 CSV' }));
  await waitFor(() => expect(objectUrl).toHaveBeenCalledTimes(1));
  expect(await readBlob(objectUrl.mock.calls[0][0])).toContain('"\'=妥投量（kWh）"');
  toBlob.mockImplementationOnce((callback) => callback(null));
  fireEvent.click(within(result).getByRole('button', { name: '导出图表' }));
  await screen.findByText('无法生成图表图片。');
});

/**
 * 真正卸载工作台与缓存，刷新只恢复核实入口，不能重新发起已接收的问数。
 */
it.each(['已结束', '执行中', '未接收', '主动新建'])('回执丢失后刷新，原问%s', async (scenario) => {
  const question = '本周净销量是多少？';
  const posted: string[] = [];
  const verified: string[] = [];
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === '/query/sources')
      return [
        { id: '1', name: '物流' },
        { id: '2', name: '其他来源' },
      ];
    if (path.startsWith('/query/conversations')) return [];
    if (path === '/query/requests') {
      // 只有首次请求丢失回执。
      posted.push(options!.command!);
      if (posted.length === 1) throw new Error('提交回执丢失');
      return { id: 'retry' };
    }
    if (path === '/query/requests/receipt?sourceId=1') {
      // 已接收的轮次只返回原编号，未知提交返回空回执。
      verified.push(options!.command!);
      return scenario === '未接收' ? null : { id: 'original' };
    }
    return { ...ended('original'), state: scenario === '执行中' ? 'EXECUTING' : 'WAIT_EXPIRED' };
  });
  const first = mount('/query?source=1');
  const input = await screen.findByRole('textbox', { name: '输入问题' });
  await waitFor(() => expect(input).toBeEnabled());
  fireEvent.change(input, { target: { value: question } });
  fireEvent.keyDown(input, { key: 'Enter' });
  await screen.findByText('提交回执丢失');
  expect(JSON.stringify(sessionStorage)).not.toContain(question);
  first.unmount();
  const other = mount('/query?source=2');
  await screen.findByText('想查什么数据？');
  expect(screen.queryByText('核实原提交')).toBeNull();
  other.unmount();
  const fresh = mount('/query?source=1');
  const verify = await screen.findByRole('button', { name: '核实原提交' });
  expect(posted).toHaveLength(1);
  expect(verified).toHaveLength(0);
  if (scenario === '主动新建') {
    // 即使同一文本，主动新建也产生独立命令。
    fireEvent.click(screen.getByText('新建问数'));
  } else {
    // 只在用户明确核实后回查。
    fireEvent.click(verify);
    await waitFor(() => expect(verified).toEqual([posted[0]]));
    if (scenario !== '未接收') {
      // 无论在途还是结束，定位原轮次且绝不重发。
      await waitFor(() => expect(fresh.router.state.location.search).toContain('request=original'));
      expect(posted).toHaveLength(1);
      return;
    }
    await screen.findByText(/未查到原提交/);
    expect(posted).toHaveLength(1);
  }
  const next = screen.getByRole('textbox', { name: '输入问题' });
  fireEvent.change(next, { target: { value: question } });
  fireEvent.keyDown(next, { key: 'Enter' });
  await waitFor(() => expect(posted).toHaveLength(2));
  expect(posted[1] === posted[0]).toBe(scenario === '未接收');
});

/**
 * 同一轮分两次补名单，历史往返按顺序展示且不重复累计文本。
 */
it('继续补足名单时使用独立命令并只播报最新的追问', async () => {
  const answers: string[] = [];
  const commands: unknown[] = [];
  const prompts = ['请列出对象名称', '还差 1 个'];
  /**
   * 只用工作台真实提交的答复推进追问进度，缺失答复时不能模拟成功。
   */
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === '/query/sources') return [{ id: '1', name: '能耗' }];
    if (path.startsWith('/query/conversations')) return [];
    if (options?.method === 'POST') {
      // 只允许原请求的澄清入口。
      expect(path).toBe('/query/requests/answer/clarifications');
      const body = options.body;
      if (
        !body ||
        typeof body !== 'object' ||
        !('answer' in body) ||
        typeof body.answer !== 'string'
      ) {
        // 防止请求体字段变化时，空答复也被计为已完成的一轮。
        throw new Error('澄清请求缺少文字答复');
      }
      answers.push(body.answer);
      commands.push(options.command);
      return { id: 'answer' };
    }
    return {
      ...ended('answer'),
      state: answers.length === 2 ? 'RESULT_DELIVERED' : 'WAITING',
      clarification: prompts[Math.min(answers.length, 1)],
      supplement: answers.join('；') || null,
      clarifications: answers.map((answer, i) => ({ prompt: prompts[i], answer })),
      result:
        answers.length < 2
          ? null
          : {
              ...series,
              series: null,
              columns: [{ name: 'value', label: '用电量' }],
              rows: [['367']],
            },
    };
  });
  mount();
  const turn = within(await screen.findByRole('region', { name: '当前轮次' }));
  for (const [i, text] of ['甲、乙、丙、丁', '戊'].entries()) {
    // 新一轮追问出现后再提交对应答复。
    await waitFor(() => expect(turn.getByRole('status')).toHaveTextContent(prompts[i]));
    const input = screen.getByRole('textbox', { name: '补充条件' });
    await waitFor(() => expect(input).toBeEnabled());
    fireEvent.change(input, { target: { value: text } });
    fireEvent.keyDown(input, { key: 'Enter' });
  }
  expect(await screen.findByRole('article', { name: '查询结果' })).toBeVisible();
  expect(new Set(commands).size).toBe(2);
  expect(answers).toEqual(['甲、乙、丙、丁', '戊']);
  for (const value of [...prompts, ...answers]) {
    expect(turn.getAllByText(value)).toHaveLength(1);
  }
  expect(turn.queryByText(answers.join('；'))).not.toBeInTheDocument();
});

/**
 * 澄清和正常重查命令分别绑定当前轮次，不重发已确认的旧执行。
 */
it('断线后的澄清重试复用命令，重新查询清除原上下文继承', async () => {
  let waiting = true;
  const submissions: unknown[] = [];
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === '/query/sources') return [{ id: '1', name: '能耗' }];
    if (path.startsWith('/query/conversations')) return [];
    if (options?.method === 'POST') {
      submissions.push(options);
      if (submissions.length === 1) throw new Error('网络断开');
      waiting = false;
      return { id: path.endsWith('/clarifications') ? 'answer' : 'fresh' };
    }
    return waiting
      ? { ...ended('answer'), state: 'WAITING', clarification: '哪一个车间？' }
      : {
          ...ended('answer'),
          state: 'RESULT_DELIVERED',
          result: {
            ...series,
            series: null,
            columns: [{ name: 'value', label: '用电量' }],
            rows: [['12']],
          },
        };
  });
  const { router } = mount();
  const currentTurn = within(await screen.findByRole('region', { name: '当前轮次' }));
  expect(currentTurn.getByRole('status')).toHaveTextContent('哪一个车间？');
  expect(currentTurn.queryByAltText('')).not.toBeInTheDocument();
  const input = screen.getByRole('textbox', { name: '补充条件' });
  fireEvent.change(input, { target: { value: '第二车间' } });
  fireEvent.keyDown(input, { key: 'Enter', shiftKey: true });
  expect(submissions).toHaveLength(0);
  fireEvent.keyDown(input, { key: 'Enter' });
  await screen.findByText('网络断开');
  const resend = screen.getByRole('button', { name: '发送问题' });
  await waitFor(() => expect(resend).toBeEnabled());
  await act(async () => fireEvent.submit(resend.closest('form')!));
  await waitFor(() => expect(submissions).toHaveLength(2));
  expect(await screen.findByRole('article', { name: '查询结果' }, { timeout: 5000 })).toBeVisible();
  expect(submissions[0]).toEqual(submissions[1]);
  expect(submissions[1]).toMatchObject({ body: { answer: '第二车间' } });
  fireEvent.click(screen.getByRole('button', { name: '重新查询' }));
  await waitFor(() => expect(router.state.location.search).toContain('request=fresh'));
  expect(submissions[2]).toMatchObject({ body: { inheritContext: false, previousId: 'answer' } });
});

/**
 * 活动轮次订阅状态并允许停止，过期结果与网络错误都有可恢复的提示。
 */
it('核实原执行时可以停止问数并关闭事件订阅', async () => {
  let state: Snapshot['state'] = 'EXECUTING';
  let failure = true;
  const event = { addEventListener: vi.fn(), close: vi.fn() };
  vi.stubGlobal(
    'EventSource',
    vi.fn(
      class {
        /**
         * 将本轮流连接绑定到用例可控的事件目标。
         */
        constructor() {
          return event;
        }
      },
    ),
  );
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '物流' }];
    if (path.startsWith('/query/conversations')) return [];
    if (path.endsWith('/cancel')) {
      if (failure) {
        failure = false;
        throw new Error('稍后停止');
      }
      state = 'USER_CANCELLED';
      return {};
    }
    return { ...ended('answer'), state, executionState: 'UNKNOWN', runVersion: 2 };
  });
  mount();
  await screen.findByText('正在核实查询结果');
  expect(event.addEventListener).toHaveBeenCalledWith('query.updated', expect.any(Function));
  act(() => event.addEventListener.mock.calls[0][1]());
  fireEvent.click(screen.getByRole('button', { name: '停止问数' }));
  await screen.findByText('稍后停止');
  fireEvent.click(screen.getByRole('button', { name: '停止问数' }));
  await screen.findByText('问数已取消。');
  act(() => {
    event.addEventListener.mock.calls[0][1](
      new MessageEvent('query.updated', {
        data: JSON.stringify({ id: 'answer', state: 'USER_CANCELLED', runVersion: 2 }),
      }),
    );
  });
  expect(event.close).toHaveBeenCalled();
});

/**
 * 说明等待期间可读原值、展开明细，只有当前修订的完成事件能更新正文。
 */
it('先交付单值和明细，再原位接收当前修订的 SSE 说明', async () => {
  const connections: EventTarget[] = [];
  vi.stubGlobal(
    'EventSource',
    vi.fn(
      class extends EventTarget {
        /**
         * 记录每次重连的独立通道，供用例核对切换前后的事件。
         */
        constructor() {
          super();
          connections.push(this);
        }

        /** 模拟关闭当前连接。 */
        close = vi.fn();
      },
    ),
  );
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations')) return [];
    return {
      ...ended('answer'),
      state: 'RESULT_DELIVERED',
      result: {
        ...series,
        columns: [{ name: 'value', label: '商品种数' }],
        rows: [['4']],
        unit: '种',
        series: null,
      },
      explanation: { revision: 2, status: 'GENERATING', text: null },
    };
  });
  mount();
  const answer = await screen.findByRole('heading', { name: '本次查询的商品种数为 4 种。' });
  expect(answer).toBeVisible();
  expect(screen.getByText('正在生成说明')).toBeVisible();
  const details = screen.getByRole('button', { name: '数据明细' });
  details.focus();
  fireEvent.click(details);
  expect(screen.getByRole('cell', { name: '4' })).toBeVisible();
  const events = connections.at(-1)!;
  const message = {
    id: 'answer',
    state: 'RESULT_DELIVERED',
    runVersion: 1,
    explanationStatus: 'COMPLETED',
    explanationText: '共有 4 种。',
  };
  // 过期修订仅触发回读，当前修订才直接出现在页面上。
  await act(async () => {
    events.dispatchEvent(
      new MessageEvent('query.updated', {
        data: JSON.stringify({ ...message, explanationRevision: 1 }),
      }),
    );
  });
  expect(screen.queryByText(message.explanationText)).not.toBeInTheDocument();
  expect(answer).toHaveTextContent('本次查询的商品种数为 4 种。');
  act(() => {
    events.dispatchEvent(
      new MessageEvent('query.updated', {
        data: JSON.stringify({ ...message, explanationRevision: 2 }),
      }),
    );
  });
  expect(await screen.findByRole('heading', { name: message.explanationText })).toBe(answer);
  expect(screen.queryByText('正在生成说明')).not.toBeInTheDocument();
  expect(details).toHaveFocus();
  expect(details).toHaveAttribute('aria-expanded', 'true');
  expect(screen.getByRole('cell', { name: '4' })).toBeVisible();
});

/**
 * 回包丢失时先核对旧命令，每次点击只受理一个新修订。
 */
it.each([true, false])('恢复丢失的说明重试回执，旧命令已受理 %s', async (previousAccepted) => {
  const submitted: string[] = [];
  const receipts = new Map<string, Explanation>();
  let explanation: Explanation = { revision: 1, status: 'FAILED', text: null };
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === '/query/sources') return [{ id: '1', name: '能耗' }];
    if (path.startsWith('/query/conversations')) return [];
    if (path === '/query/requests/answer/explanations') {
      // 首次传输丢失回包，覆盖服务端已经受理和未收到请求两条分支。
      const key = options?.command ?? '';
      submitted.push(key);
      if (submitted.length === 1) {
        if (previousAccepted) {
          // 服务端已生成并失败，详情会先展示这次失败。
          explanation = { revision: 2, status: 'FAILED', text: null };
          receipts.set(key, explanation);
        }
        throw new Error('模拟回包丢失');
      }
      const recorded = receipts.get(key);
      if (recorded) return recorded;
      // 只为第一次收到的命令创建修订，旧命令返回原记录。
      explanation = { revision: explanation.revision + 1, status: 'QUEUED', text: null };
      receipts.set(key, explanation);
      return explanation;
    }
    return { ...ended('answer'), state: 'RESULT_DELIVERED', result: series, explanation };
  });
  const { client } = mount();
  fireEvent.click(await screen.findByRole('button', { name: '重试说明' }));
  expect(await screen.findByText('模拟回包丢失')).toBeVisible();
  const detailKey = ['workbench-request', '1', 'answer'];
  await waitFor(() => {
    // 页面已回读实际修订且可以再次操作。
    expect(client.isFetching({ queryKey: detailKey })).toBe(0);
    expect(client.getQueryData<Snapshot>(detailKey)?.explanation?.revision).toBe(
      previousAccepted ? 2 : 1,
    );
  });

  fireEvent.click(screen.getByRole('button', { name: '重试说明' }));

  expect(await screen.findByText('说明排队中')).toBeVisible();
  expect(submitted[0]).toBeTruthy();
  expect(submitted[1]).toBe(submitted[0]);
  expect(submitted).toHaveLength(previousAccepted ? 3 : 2);
  expect(new Set(submitted).size).toBe(previousAccepted ? 2 : 1);
  expect(client.getQueryData<Snapshot>(detailKey)?.explanation?.revision).toBe(
    previousAccepted ? 3 : 2,
  );
});

/**
 * 切换往返多个轮次时，只使用该轮仍未核实的重试编号。
 */
it('切到其他轮次重试后仍能核实原轮次的重试回执', async () => {
  const submitted: {
    /** 实际发起说明重试的问数轮次。 */
    id: string;
    /** 该次说明重试的幂等编号。 */
    key?: string;
  }[] = [];
  const replies = new Map<string, Explanation>();
  const failed: Explanation = { revision: 1, status: 'FAILED', text: null };
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === '/query/sources') return [{ id: '1', name: '能耗' }];
    if (path.startsWith('/query/conversations')) return [];
    const [, , , id, action] = path.split('/');
    if (action === 'explanations') {
      // A 的首次提交没有回包，B 与 A 的后续提交能够受理。
      submitted.push({ id, key: options?.command });
      if (submitted.length === 1) throw new Error('模拟 A 回包丢失');
      const accepted: Explanation = { revision: 2, status: 'QUEUED', text: null };
      replies.set(id, accepted);
      return accepted;
    }
    return {
      ...ended(id),
      state: 'RESULT_DELIVERED',
      result: series,
      explanation: replies.get(id) ?? failed,
    };
  });
  const { router, client } = mount('/query?source=1&request=A');
  fireEvent.click(await screen.findByRole('button', { name: '重试说明' }));
  expect(await screen.findByText('模拟 A 回包丢失')).toBeVisible();
  await waitFor(() =>
    expect(client.isFetching({ queryKey: ['workbench-request', '1', 'A'] })).toBe(0),
  );

  await act(async () => router.navigate('/query?source=1&request=B'));
  fireEvent.click(await screen.findByRole('button', { name: '重试说明' }));
  expect(await screen.findByText('说明排队中')).toBeVisible();

  await act(async () => router.navigate('/query?source=1&request=A'));
  fireEvent.click(await screen.findByRole('button', { name: '重试说明' }));
  expect(await screen.findByText('说明排队中')).toBeVisible();
  expect(submitted.map(({ id }) => id)).toEqual(['A', 'B', 'A']);
  expect(submitted[0]?.key).toBeTruthy();
  expect(submitted[1]?.key).not.toBe(submitted[0]?.key);
  expect(submitted[2]?.key).toBe(submitted[0]?.key);
});

/**
 * 旧页面回执迟到时，保留新页面刚写入的待核实命令。
 */
it('保留重新挂载页面保存的待核实说明命令', async () => {
  const submitted: (string | undefined)[] = [];
  const explanation: Explanation = { revision: 2, status: 'FAILED', text: null };
  let releaseOld!: (receipt: Explanation) => void;
  const oldReceipt = new Promise<Explanation>((resolve) => {
    // 允许新实例先核实旧命令并写入新编号。
    releaseOld = resolve;
  });
  vi.mocked(api).mockImplementation(async (path, options) => {
    // 工作台继续显示同一个有资格生成说明的轮次。
    if (path === '/query/sources') {
      // 所有读取均限定同一个可用来源。
      return [{ id: '1', name: '订单' }];
    }
    if (path.startsWith('/query/conversations')) {
      // 当前测试通过轮次地址进入，无需额外历史。
      return [];
    }
    if (path === '/query/requests/answer/explanations') {
      // 两个实例回查同一旧修订，新命令的回执模拟丢失。
      submitted.push(options?.command);
      if (submitted.length === 1) {
        // 保留旧实例请求直到新命令发出。
        return oldReceipt;
      }
      if (submitted.length === 2) {
        // 新实例先收到可继续的旧回执。
        return explanation;
      }
      throw new Error('模拟新命令回执丢失');
    }
    const result = {
      ...series,
      columns: [{ name: 'value', label: '订单金额' }],
      rows: [['40.00']],
      series: null,
      unit: '元',
    };
    return { ...ended('answer'), state: 'RESULT_DELIVERED', result, explanation };
  });

  const first = mount();
  fireEvent.click(await screen.findByRole('button', { name: '重试说明' }));
  first.unmount();

  mount();
  fireEvent.click(await screen.findByRole('button', { name: '重试说明' }));
  expect(await screen.findByText('模拟新命令回执丢失')).toBeVisible();

  const storageKey = 'dataocean:query-explanation:7:answer';
  expect(submitted[0]).toBe(submitted[1]);
  expect(sessionStorage.getItem(storageKey)).toBe(submitted[2]);

  await act(async () => {
    // 旧实例收到同一回执后，续作资格已经属于新页面。
    releaseOld(explanation);
    await oldReceipt;
  });

  expect(sessionStorage.getItem(storageKey)).toBe(submitted[2]);
  expect(submitted).toHaveLength(3);
});

/**
 * 页面重新挂载后，只核实原轮次的提交编号。
 */
it('刷新页面后沿用原说明重试编号，确认回执后清理', async () => {
  const submitted: (string | undefined)[] = [];
  let explanation: Explanation = { revision: 1, status: 'FAILED', text: null };
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === '/query/sources') return [{ id: '1', name: '订单' }];
    if (path.startsWith('/query/conversations')) return [];
    if (path === '/query/requests/answer/explanations') {
      // 第一次请求丢包，重新发送原编号后成功受理。
      submitted.push(options?.command);
      if (submitted.length === 1) throw new Error('模拟刷新前请求丢包');
      explanation = { revision: 2, status: 'QUEUED', text: null };
      return explanation;
    }
    const result = {
      ...series,
      columns: [{ name: 'value', label: '订单金额' }],
      rows: [['40.00']],
      series: null,
      unit: '元',
    };
    return { ...ended('answer'), state: 'RESULT_DELIVERED', result, explanation };
  });
  const first = mount();
  fireEvent.click(await screen.findByRole('button', { name: '重试说明' }));
  expect(await screen.findByText('模拟刷新前请求丢包')).toBeVisible();
  const storageKey = 'dataocean:query-explanation:7:answer';
  expect(submitted[0]).toBeTruthy();
  expect(sessionStorage.getItem(storageKey)).toBe(submitted[0]);
  first.unmount();

  mount();
  fireEvent.click(await screen.findByRole('button', { name: '重试说明' }));

  expect(await screen.findByText('说明排队中')).toBeVisible();
  expect(submitted).toEqual([submitted[0], submitted[0]]);
  await waitFor(() => expect(sessionStorage.getItem(storageKey)).toBeNull());
});

/**
 * 失效的结果和无图表的响应不能从下载入口复用旧结果。
 */
it('下载时重新检查结果，拒绝过期快照和非时序图表', async () => {
  vi.mocked(api).mockResolvedValueOnce({ result: null });
  await expect(downloadResult('expired')).rejects.toThrow('当前结果已不可下载。');
  vi.mocked(api).mockResolvedValueOnce({ result: { ...series, series: null } });
  await expect(downloadChart('ordinary')).rejects.toThrow('当前图表已不可下载。');
});

/**
 * 用户切换数据源后，不展示旧来源的历史或权限数据。
 */
it('失去数据源资格后保留切换入口并拒绝原会话', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '2', name: '工业能耗' }];
    if (path.startsWith('/query/conversations')) return [];
    throw new ApiError(403001, '权限不足');
  });
  const { router } = mount('/query?source=1&request=answer');
  await screen.findByText('当前数据源已不可访问，请选择其他数据源。');
  fireEvent.mouseDown(screen.getByRole('combobox', { name: '数据源' }));
  const options = await screen.findAllByText('工业能耗');
  const option = options.find((item) => item.closest('.ant-select-item-option'));
  expect(option).toBeTruthy();
  fireEvent.click(option!);
  expect(router.state.location.search).toBe('?source=2');
  expect(vi.mocked(api).mock.calls.some(([path]) => path === '/query/requests/answer')).toBe(false);
});

/**
 * 同一会话的轮次失效后，按独立确认的来源资格决定是否允许无上下文的新问题。
 */
it.each([
  '首次回看',
  '定时核对',
  '随后撤权',
  '刷新较早轮次',
  '刷新时轮次不属该会话',
  '刷新时会话不属该来源',
  '刷新时已撤权',
])('%s时分开处理旧答案和新提问权限', async (scenario) => {
  const conversationId = 'energy';
  const oldQuestion = '原来的能耗问答';
  const newQuestion = '按当前口径查询昨日净用电量';
  const sources = [{ id: '1', name: '能耗', askBlockedCode: 0 }];
  const otherSources = [{ id: '2', name: '其他来源', askBlockedCode: 0 }];
  const restoring = scenario.startsWith('刷新');
  const wrongTurn = scenario === '刷新时轮次不属该会话';
  const wrongSource = scenario === '刷新时会话不属该来源';
  const linkedConversation = wrongSource ? 'other-source-conversation' : conversationId;
  const newAnswer = {
    ...ended('current'),
    conversationId,
    question: newQuestion,
    state: 'RESULT_DELIVERED',
    result: {
      ...series,
      columns: [{ name: 'value', label: '净用电量' }],
      rows: [['13.500']],
      series: null,
    },
  };
  let stale = scenario === '首次回看' || restoring;
  let revoked = scenario === '刷新时已撤权';
  let accepted = false;
  vi.mocked(api).mockImplementation(async (path, options) => {
    // 对话导航通过独立接口确认，不依赖旧答案是否还可读。
    if (path === '/query/sources') return revoked ? otherSources : sources;
    if (path === '/query/conversations?sourceId=1') {
      return [
        {
          id: conversationId,
          title: '能耗对话',
          latestRequestId: accepted ? 'current' : scenario === '首次回看' ? 'answer' : 'later',
          updatedAt: newAnswer.updatedAt,
        },
      ];
    }
    if (path === `/query/conversations/${conversationId}/requests`) {
      return [
        ...(accepted ? [newAnswer] : []),
        { id: 'later' },
        ...(wrongTurn ? [] : [{ id: 'answer' }]),
      ];
    }
    if (path.startsWith('/query/workbench/refresh?')) {
      return {
        sources: revoked ? otherSources : sources,
        turns: [],
      };
    }
    if (path === '/query/requests' && options?.method === 'POST') {
      accepted = true;
      return { id: 'current' };
    }
    if (path === '/query/requests/current') return newAnswer;
    if (path === '/query/requests/answer' || path === '/query/requests/later') {
      if (stale) throw new ApiError(409301, '查询使用的知识依据已失效');
      return {
        ...newAnswer,
        id: path.endsWith('/answer') ? 'answer' : 'later',
        question: oldQuestion,
        result: { ...newAnswer.result, rows: [['9.250']] },
      };
    }
    return [];
  });
  // 刷新从既有的历史轮次地址进入，组件没有已读快照或旧会话状态。
  const { client, router } = mount(
    restoring ? `/query?source=1&request=answer&conversation=${linkedConversation}` : undefined,
  );
  if (wrongTurn || wrongSource || revoked) {
    // 只有当前来源下的会话轮次匹配时，地址里的编号才能用于继续提问。
    await screen.findByText(
      revoked ? '当前数据源已不可访问，请选择其他数据源。' : '该轮问答已不可回看。',
    );
    if (wrongTurn) {
      await waitFor(() =>
        expect(client.getQueryData(['workbench-turns', conversationId])).toEqual([{ id: 'later' }]),
      );
    }
    if (wrongSource) {
      await screen.findByRole('button', { name: '能耗对话' });
      expect(vi.mocked(api).mock.calls.some(([path]) => path.includes(linkedConversation))).toBe(
        false,
      );
    }
    expect(screen.getByRole('textbox', { name: '输入问题' })).toBeDisabled();
    expect(screen.getByRole('button', { name: '发送问题' })).toBeDisabled();
    expect(screen.queryByText(/新问题不会继承旧条件/)).not.toBeInTheDocument();
    return;
  }
  if (!stale) {
    // 在非最新轮次先读到旧答案，再由联合核对收起它。
    expect(await screen.findByRole('heading', { name: /9\.250/ })).toBeVisible();
    stale = true;
    await act(async () => client.invalidateQueries({ queryKey: ['workbench-sources', '7'] }));
    expect(client.getQueryData(turnKey('1', 'answer'))).toBeNull();
  }
  const input = screen.getByRole('textbox', { name: '输入问题' });
  expect(await screen.findByText(/新问题不会继承旧条件/)).toBeVisible();
  expect(screen.queryByText(oldQuestion)).not.toBeInTheDocument();
  expect(screen.queryByRole('heading', { name: /9\.250/ })).not.toBeInTheDocument();
  expect(screen.queryByText('当前权限不足，无法读取该轮问数。')).not.toBeInTheDocument();
  expect(input).toBeEnabled();
  fireEvent.change(input, { target: { value: newQuestion } });

  if (scenario === '随后撤权') {
    // 来源实际撤销后立即禁用，草稿和任何发送事件都无法发起新请求。
    revoked = true;
    await act(async () => client.invalidateQueries({ queryKey: ['workbench-sources', '7'] }));
    expect(await screen.findByText('当前数据源已不可访问，请选择其他数据源。')).toBeVisible();
    expect(input).toBeDisabled();
    expect(screen.getByRole('button', { name: '发送问题' })).toBeDisabled();
    fireEvent.submit(input.closest('form')!);
    expect(vi.mocked(api).mock.calls.some(([, options]) => options?.method === 'POST')).toBe(false);
    return;
  }

  fireEvent.keyDown(input, { key: 'Enter' });
  expect(await screen.findByRole('heading', { name: /13\.500/ })).toBeVisible();
  expect(router.state.location.search).toContain('request=current');
  const submissions = vi.mocked(api).mock.calls.filter(([, options]) => options?.method === 'POST');
  expect(submissions).toHaveLength(1);
  expect(submissions[0][0]).toBe('/query/requests');
  expect(submissions[0][1]?.body).toEqual({
    sourceId: '1',
    question: newQuestion,
    conversationId,
    inheritContext: false,
  });
  expect(screen.queryByText(oldQuestion)).not.toBeInTheDocument();
  expect(screen.queryByRole('heading', { name: /9\.250/ })).not.toBeInTheDocument();
});

/**
 * 来源先恢复时保留原补充草稿，核实轮次状态后才向原轮次提交。
 */
it('联合核对故障恢复期间不把补充条件当作新问题提交', async () => {
  const snapshot = {
    ...ended('answer'),
    state: 'WAITING',
    clarification: '请补充要查询的仓库。',
  };
  const draft = '华东仓';
  let phase = 'waiting';
  let resume!: (row: Snapshot) => void;
  const pendingDetail = new Promise<Snapshot>((resolve) => {
    // 让来源先恢复，原轮次详情由测试稍后释放。
    resume = resolve;
  });
  const apiMock = vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存', askBlockedCode: 0 }];
    if (path.startsWith('/query/workbench/refresh?')) {
      // 这次是连接故障，原轮次在服务端仍等待补充。
      throw new ApiError(503001, '暂时无法核对');
    }
    if (path === '/query/requests/answer') return phase === 'recovering' ? pendingDetail : snapshot;
    if (path === '/query/requests/answer/clarifications') return { id: 'answer' };
    return [];
  });
  const { client } = mount();
  /**
   * 单独统计原轮次详情回读，排除来源核验与补充条件的请求。
   */
  const detailReads = () =>
    apiMock.mock.calls.filter(([path]) => path === '/query/requests/answer');
  fireEvent.change(await screen.findByRole('textbox', { name: '补充条件' }), {
    target: { value: draft },
  });
  expect(screen.getByText('3 / 600')).toBeVisible();
  await act(async () => client.invalidateQueries({ queryKey: ['workbench-sources', '7'] }));
  expect(await screen.findByText('暂时无法核对数据源')).toBeVisible();

  const countBeforeRecovery = detailReads().length;
  phase = 'recovering';
  fireEvent.click(screen.getByRole('button', { name: '重新读取' }));
  await waitFor(() => expect(detailReads().length).toBeGreaterThan(countBeforeRecovery));
  const verifyingInput = screen.getByRole('textbox', { name: '输入问题' });
  expect(verifyingInput).toHaveValue(draft);
  expect(verifyingInput).toBeDisabled();
  expect(screen.getByRole('button', { name: '发送问题' })).toBeDisabled();
  expect(screen.queryByText(/新问题不会继承旧条件/)).not.toBeInTheDocument();
  fireEvent.submit(verifyingInput.closest('form')!);
  expect(apiMock.mock.calls.some(([, options]) => options?.method === 'POST')).toBe(false);

  await act(async () => resume(snapshot));
  const restoredInput = await screen.findByRole('textbox', { name: '补充条件' });
  expect(restoredInput).toHaveValue(draft);
  expect(restoredInput).toBeEnabled();
  fireEvent.keyDown(restoredInput, { key: 'Enter' });
  await waitFor(() => {
    // 仅允许向原轮次补充，不能创建独立问数请求。
    const posts = apiMock.mock.calls.filter(([, options]) => options?.method === 'POST');
    expect(posts).toHaveLength(1);
    expect(posts[0][0]).toBe('/query/requests/answer/clarifications');
    expect(posts[0][1]?.body).toEqual({ answer: draft });
  });
});

/**
 * 正常接口只返回一条摘要。终态事件重放和后续回读不能新增失败卡片或再次提交。
 */
it('单次问数失败在重复通知与详情回读后只显示一份失败和反馈进度', async () => {
  const stream = Object.assign(new EventTarget(), { close: vi.fn() });
  vi.stubGlobal(
    'EventSource',
    class {
      /**
       * 让测试使用正式订阅逻辑，只替代浏览器连接。
       */
      constructor() {
        return stream;
      }
    },
  );
  const failed = {
    ...ended('only'),
    conversationId: 'only',
    state: 'TECHNICAL_FAILURE',
    failureDetail: '模型服务中断',
  };
  let finished = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '零售' }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path === '/query/requests') return { id: 'only' };
    if (path === '/query/conversations/only/requests') return [{ id: 'only' }];
    if (path.endsWith('/feedback-supplements')) {
      return { status: 'PENDING_ASSIGNMENT', version: 1, entries: [], canSubmit: false };
    }
    return finished ? failed : { ...failed, state: 'RETRIEVING', failureDetail: null };
  });
  const { client } = mount('/query?source=1');
  await screen.findByText('想查什么数据？');
  const input = screen.getByLabelText('输入问题');
  fireEvent.change(input, { target: { value: failed.question } });
  fireEvent.keyDown(input, { key: 'Enter' });
  await screen.findByText('正在理解问题和检索知识');
  finished = true;
  act(() => {
    // 模拟同一终态连续送达，仍由详情接口确认完整失败原因。
    stream.dispatchEvent(new MessageEvent('query.updated', { data: JSON.stringify(failed) }));
    stream.dispatchEvent(new MessageEvent('query.updated', { data: JSON.stringify(failed) }));
  });
  await screen.findByText('反馈进度');
  await act(() => client.invalidateQueries({ queryKey: turnKey('1', 'only') }));
  expect(screen.getByText('模型服务中断')).toBeVisible();
  // 重查和发送按钮以中文命名，装饰图标不参与读屏。
  expect(screen.getByRole('button', { name: '重新查询' })).toBeVisible();
  expect(screen.queryByRole('img', { name: /^(reload|arrow-up)$/ })).toBeNull();
  expect(screen.getByText('反馈进度')).toBeVisible();
  expect(screen.queryByRole('region', { name: '历史问答' })).toBeNull();
  expect(vi.mocked(api).mock.calls.filter(([path]) => path === '/query/requests')).toHaveLength(1);
});

/**
 * 失败回执与反馈进度按请求编号归属，重复摘要只展示一次，同文重查保留两次真实结果。
 */
it('同一轮失败和反馈只展示一次，同文重查仍是独立轮次', async () => {
  const failed = { ...ended('answer'), state: 'TECHNICAL_FAILURE', failureDetail: '模型服务中断' };
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path.endsWith('/feedback-supplements')) {
      // 每个独立请求都允许查看自己的进度。
      return { status: 'PENDING_ASSIGNMENT', version: 1, entries: [], canSubmit: false };
    }
    if (path.endsWith('/requests')) {
      // 刷新回看时，同一编号在当前和历史位置都可能被重复提供。
      return [{ id: 'answer' }, { id: 'answer' }, { id: 'old' }, { id: 'old' }];
    }
    return path.endsWith('/old') ? { ...failed, id: 'old' } : failed;
  });
  mount();
  await screen.findByRole('button', { name: failed.question });
  await waitFor(() => expect(screen.getAllByText('反馈进度')).toHaveLength(2));
  expect(screen.getAllByText('模型服务中断')).toHaveLength(2);
  expect(screen.getAllByRole('button', { name: /重新查询/ })).toHaveLength(1);
  expect(screen.getAllByRole('region', { name: '历史问答' })).toHaveLength(1);
});

/**
 * 新轮次首读和会话摘要可能先后返回，交接期间同源旧问仍可回看。
 */
it.each(['追问', '重查', '核实回执'])(
  '%s受理后首读期间保留已核权历史，切换会话不串轮',
  async (mode) => {
    const failed = {
      ...ended('answer'),
      state: 'TECHNICAL_FAILURE',
      failureDetail: '模型服务中断',
    };
    let resolveDetail!: (value: Snapshot) => void;
    const pendingDetail = new Promise<Snapshot>((resolve) => {
      // 让新轮首读晚于会话列表到达。
      resolveDetail = resolve;
    });
    let accepted = false;
    vi.mocked(api).mockImplementation(async (path, options) => {
      if (path === '/query/sources') return [{ id: '1', name: '库存' }];
      if (path.startsWith('/query/conversations?')) {
        return [{ id: 'other-conversation', title: '另一段会话', latestRequestId: 'other' }];
      }
      if (path === '/query/requests' && options?.method === 'POST') {
        // 只提交一次，核实场景中服务端已受理但响应丢失。
        accepted = true;
        if (mode === '核实回执') throw new Error('提交回执丢失');
        return { id: 'next' };
      }
      if (path === '/query/requests/receipt?sourceId=1&conversationId=answer-conversation') {
        // 主动核实只回送已经创建的轮次编号。
        return { id: 'next' };
      }
      if (path.endsWith('/feedback-supplements')) {
        return { status: 'PENDING_ASSIGNMENT', version: 1, entries: [], canSubmit: false };
      }
      if (path === '/query/conversations/answer-conversation/requests') {
        return [...(accepted ? [{ id: 'next' }] : []), { id: 'answer' }, { id: 'first' }];
      }
      if (path.startsWith('/query/workbench/refresh?')) {
        // 模拟原失败轮次被撤权，当前轮和较早的另一轮仍可回看。
        return {
          sources: [{ id: '1', name: '库存' }],
          turns: ['next', 'first'].map((id) => ({
            id,
            readVersion: id,
            liveResult: false,
            sqlVisible: false,
          })),
        };
      }
      if (path === '/query/requests/answer') return failed;
      if (path === '/query/requests/first')
        return { ...ended('first'), conversationId: failed.conversationId };
      if (path === '/query/requests/next') return pendingDetail;
      if (path === '/query/requests/other') return ended('other');
      return [];
    });
    const { client, router } = mount();
    await screen.findByText('反馈进度');
    await screen.findByText('first原问题');
    if (mode !== '重查') {
      // 在原问之后追加一轮问题。
      const input = screen.getByRole('textbox', { name: '输入问题' });
      fireEvent.change(input, { target: { value: '只看湖滨店呢？' } });
      fireEvent.keyDown(input, { key: 'Enter' });
    } else {
      // 重查发送的是原问题，尚未发出的追问仍属于原轮次。
      fireEvent.change(screen.getByLabelText('输入问题'), { target: { value: '修改后的草稿' } });
      fireEvent.click(screen.getByRole('button', { name: /重新查询/ }));
    }
    if (mode === '核实回执') {
      // 核对期间用户可能已改写草稿，不把未提交的内容当作受理问题显示。
      await screen.findByText('提交回执丢失');
      fireEvent.change(screen.getByLabelText('输入问题'), { target: { value: '修改后的草稿' } });
      fireEvent.click(await screen.findByRole('button', { name: '核实原提交' }));
    }
    await screen.findByText('正在读取查询进度');
    expect(screen.queryByText('修改后的草稿')).toBeNull();
    expect(screen.getByText('first原问题')).toBeVisible();
    expect(screen.getByText('模型服务中断')).toBeVisible();
    expect(screen.getByText('反馈进度')).toBeVisible();
    expect(screen.queryByRole('button', { name: /重新查询/ })).toBeNull();

    const next = { ...ended('next'), conversationId: failed.conversationId };
    if (mode !== '重查') {
      // 新轮到达后只保留一份原反馈，随后收回原轮权限，不能继续展示原问或进度。
      await act(async () => resolveDetail(next));
      await screen.findByRole('region', { name: '当前轮次' });
      expect(screen.getByText('反馈进度')).toBeVisible();
      await act(async () => client.invalidateQueries({ queryKey: ['workbench-sources', '7'] }));
      await screen.findByText('该轮问答已不可回看。');
      expect(screen.queryByText('模型服务中断')).toBeNull();
      expect(screen.queryByText('反馈进度')).toBeNull();
    }

    fireEvent.click(screen.getByRole('button', { name: '另一段会话' }));
    await screen.findByText('other原问题');
    if (mode === '重查') {
      // 切走后首读回包迟到，不恢复旧会话。
      await act(async () => resolveDetail(next));
    }
    expect(screen.queryByText('first原问题')).toBeNull();
    expect(screen.queryByText('模型服务中断')).toBeNull();
    expect(screen.queryByText('反馈进度')).toBeNull();
    expect(vi.mocked(api).mock.calls.filter(([url]) => url === '/query/requests')).toHaveLength(1);
    // 回到原轮次时，只有实际提交的那份草稿可以清空。
    await act(async () => router.navigate('/query?source=1&request=answer'));
    expect(screen.getByLabelText('输入问题')).toHaveValue(
      mode === '重查' || mode === '核实回执' ? '修改后的草稿' : '',
    );
  },
);

/**
 * 返回工作台时，当前轮和同一会话的历史可以分别重读，任何重试都不能重新执行问题。
 */
it('回看原轮次失败时仅重试读取，展开后续问答仍定位原轮', async () => {
  let detailReads = 0;
  let historyReads = 0;
  const ids = ['7', '6', '5', '4', '3', '2', '1'];
  vi.mocked(api).mockImplementation(async (path) => {
    // 模拟本人有权读取的来源和一段超过单批长度的对话。
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path === '/query/conversations/stock/requests') {
      // 当前轮读取成功后，历史列表仍可能单独失败。
      if (++historyReads === 1) throw new Error('轮次列表暂不可用');
      return ids.map((id) => ({ id }));
    }
    if (path === '/query/requests/1' && ++detailReads === 1) throw new Error('详情暂不可用');
    return { ...ended(path.split('/').at(-1)!), conversationId: 'stock' };
  });
  const { router } = mount('/query?source=1&request=1&conversation=stock');
  fireEvent.click(await screen.findByRole('button', { name: /重\s*试/ }));
  fireEvent.click(await screen.findByRole('button', { name: '重试读取同一对话的历史' }));
  fireEvent.click(await screen.findByRole('button', { name: '查看更多后续问答' }));
  expect(await screen.findByRole('button', { name: '7原问题' })).toBeVisible();
  expect(router.state.location.search).toBe('?source=1&request=1&conversation=stock');
  expect(detailReads).toBe(2);
  expect(historyReads).toBe(2);
  expect(vi.mocked(api).mock.calls.some(([, options]) => options?.method === 'POST')).toBe(false);
});

/**
 * 从二十轮中的第三轮追问时，原窗口不能被末尾同等数量的其他记录替换。
 */
it('长对话从中间轮次追问后仍能看到原问和已展开的相邻轮次', async () => {
  const ids = Array.from({ length: 20 }, (_, index) => String(20 - index));
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path === '/query/conversations/stock/requests') return ids.map((id) => ({ id }));
    if (path === '/query/requests') {
      // 模拟摘要在新轮受理后更新。
      ids.unshift('21');
      return { id: '21' };
    }
    return { ...ended(path.split('/').at(-1)!), conversationId: 'stock' };
  });
  mount('/query?source=1&request=3');
  await screen.findByText('8原问题');
  const input = screen.getByLabelText('输入问题');
  fireEvent.change(input, { target: { value: '接着第三轮提问' } });
  fireEvent.keyDown(input, { key: 'Enter' });

  // 新详情和摘要都已交付后，仍能定位追问所依据的原轮。
  await screen.findByRole('button', { name: '20原问题' });
  expect(screen.getByRole('button', { name: '3原问题' })).toBeVisible();
  expect(screen.getByRole('button', { name: '1原问题' })).toBeVisible();
  expect(screen.getByRole('button', { name: '8原问题' })).toBeVisible();
  expect(screen.getAllByRole('region', { name: '历史问答' }).length).toBeLessThan(20);
  // 补读跨过的中间轮次后，顺序仍与原会话一致且没有重复。
  fireEvent.click(screen.getByRole('button', { name: '查看更多问答' }));
  await screen.findByRole('button', { name: '11原问题' });
  fireEvent.click(screen.getByRole('button', { name: '查看更多问答' }));
  await waitFor(() =>
    expect(
      screen
        .getAllByRole('region', { name: '历史问答' })
        .map((turn) => within(turn).getByRole('button').textContent),
    ).toEqual(
      ids
        .slice(1)
        .reverse()
        .map((id) => id + '原问题'),
    ),
  );
});

/**
 * 仅搜索能定位的失效旧问依赖搜索结果核验归属，提交被拒后仍应允许修正重试。
 */
it('旧会话发送失败保留搜索定位，受理后再退出搜索', async () => {
  let attempts = 0;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存', askBlockedCode: 0 }];
    if (path.startsWith('/query/conversations?')) return [];
    if (path.startsWith('/query/conversations/search?')) {
      return {
        items: [{ id: 'stock', title: '去年库存', latestRequestId: 'old' }],
        total: 1,
        pageNum: 1,
        pageSize: 40,
      };
    }
    if (path === '/query/requests/old') throw new ApiError(409301, '原口径失效');
    if (path === '/query/conversations/stock/requests') return [{ id: 'new' }, { id: 'old' }];
    if (path === '/query/requests') {
      // 第一次是明确拒绝，第二次才产生新轮次。
      if (!attempts++) throw new ApiError(400001, '请补充时间范围');
      return { id: 'new' };
    }
    return { ...ended('new'), conversationId: 'stock' };
  });
  mount('/query?source=1');
  fireEvent.click(screen.getByText('搜索对话'));
  fireEvent.change(screen.getByLabelText('按问题搜索'), { target: { value: '去年' } });
  fireEvent.click(await screen.findByRole('button', { name: '去年库存' }));
  await screen.findByText(/新问题不会继承旧条件/);
  const input = screen.getByLabelText('输入问题');
  fireEvent.change(input, { target: { value: '库存总量' } });
  fireEvent.keyDown(input, { key: 'Enter' });
  await screen.findByText('请补充时间范围');
  expect(screen.getByLabelText('按问题搜索')).toHaveValue('去年');
  expect(input).toBeEnabled();
  expect(input).toHaveValue('库存总量');
  fireEvent.change(input, { target: { value: '昨日库存总量' } });
  fireEvent.keyDown(input, { key: 'Enter' });
  await screen.findByRole('region', { name: '当前轮次' });
  expect(screen.queryByLabelText('按问题搜索')).toBeNull();
  expect(
    vi
      .mocked(api)
      .mock.calls.filter(([path]) => path === '/query/requests')
      .map(([, options]) => options?.body),
  ).toEqual(
    ['库存总量', '昨日库存总量'].map((question) =>
      expect.objectContaining({ question, conversationId: 'stock', inheritContext: false }),
    ),
  );
});

/**
 * 新建和直接从空白页发送都退出旧筛选，未命中状态不能遮住最近对话。
 */
it.each(['新建', '发送'])('%s问数后恢复最近对话', async (mode) => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations/search?'))
      return { items: [], total: 0, pageNum: 1, pageSize: 40 };
    if (path.startsWith('/query/conversations?'))
      return [{ id: 'old', title: '近期对话', latestRequestId: 'old' }];
    if (path === '/query/requests') return { id: 'fresh' };
    if (path === '/query/requests/fresh') return ended('fresh');
    return [];
  });
  mount('/query?source=1');
  await screen.findByText('近期对话');
  fireEvent.click(screen.getByText('搜索对话'));
  fireEvent.change(screen.getByLabelText('按问题搜索'), { target: { value: '无命中' } });
  await screen.findByText('未找到匹配的对话');
  if (mode === '新建') {
    // 新建立即恢复导航，无需先发送。
    fireEvent.click(screen.getByText('新建问数'));
  } else {
    const input = screen.getByLabelText('输入问题');
    fireEvent.change(input, { target: { value: '查询库存' } });
    fireEvent.keyDown(input, { key: 'Enter' });
    await screen.findByRole('region', { name: '当前轮次' });
  }
  expect(screen.getByText('近期对话')).toBeVisible();
  expect(screen.queryByText('未找到匹配的对话')).toBeNull();
  fireEvent.click(screen.getByText('搜索对话'));
  expect(screen.getByLabelText('按问题搜索')).toHaveValue('');
});

/**
 * 提交、受理和首次快照分别到达时，原问题和真实阶段按顺序交接。
 */
it('新问题跟随实际进度交付结果，浏览器返回历史时不重放', async () => {
  let accept!: (receipt: QueryAccepted) => void;
  let read!: (snapshot: Snapshot) => void;
  const pendingReceipt = new Promise<QueryAccepted>((resolve) => {
    // 暂停正式提交回执，单独检查发送中的预览。
    accept = resolve;
  });
  const pendingDetails = new Promise<Snapshot>((resolve) => {
    // 受理后暂缓首个快照，核对真实阶段出现前的等待位置。
    read = resolve;
  });
  let snapshot: Snapshot = { ...ended('fresh'), state: 'RETRIEVING' };
  let detailsReady = false;
  vi.mocked(api).mockImplementation(async (path, options) => {
    // 同一路径先等首个快照，之后按测试推进的阶段取回实际正文。
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations')) return [];
    if (path === '/query/requests' && options?.method === 'POST') return pendingReceipt;
    return detailsReady ? snapshot : pendingDetails;
  });
  const { client, router } = mount('/query?source=1');
  await screen.findByText('想查什么数据？');
  const input = screen.getByRole('textbox', { name: '输入问题' });
  fireEvent.change(input, { target: { value: snapshot.question } });
  fireEvent.keyDown(input, { key: 'Enter' });

  const preview = within(screen.getByRole('group', { name: '正在提交的问数' }));
  const previewQuestion = preview.getByText(snapshot.question);
  expect(preview.getByRole('status')).toHaveTextContent('正在发送');
  await act(async () => accept({ id: snapshot.id }));
  await screen.findByText('正在读取查询进度');
  expect(preview.getByText(snapshot.question)).toBe(previewQuestion);
  expect(preview.getByRole('status')).toHaveTextContent('正在读取查询进度');
  expect(screen.queryByText('正在读取对话')).not.toBeInTheDocument();

  detailsReady = true;
  await act(async () => read(snapshot));
  const progress = (await screen.findByText('正在理解问题和检索知识')).closest('[role="status"]');
  expect(screen.queryByRole('group', { name: '正在提交的问数' })).not.toBeInTheDocument();
  snapshot = { ...snapshot, state: 'EXECUTING' };
  await act(async () => client.invalidateQueries({ queryKey: turnKey('1', snapshot.id) }));
  expect((await screen.findByText('正在查询数据')).closest('[role="status"]')).toBe(progress);

  snapshot = { ...snapshot, state: 'RESULT_DELIVERED', result: { ...series, series: null } };
  await act(async () => client.invalidateQueries({ queryKey: turnKey('1', snapshot.id) }));
  const result = await screen.findByRole('article', { name: '查询结果' });
  expect(result.querySelector('[data-result-entry]')).toBeInTheDocument();
  expect(within(result).getByRole('table')).toBeVisible();
  await act(async () => router.navigate(-1));
  await screen.findByText('想查什么数据？');
  await act(async () => router.navigate(1));
  const reopened = await screen.findByRole('article', { name: '查询结果' });
  expect(reopened.querySelector('[data-result-entry]')).not.toBeInTheDocument();
  expect(within(reopened).getByRole('table')).toBeVisible();
});

/**
 * 请求已接受但回包晚到时，用户当前正在查看的另一段对话应继续显示。
 */
it('旧会话的迟到提交回执不会切走当前对话', async () => {
  let accept!: (value: QueryAccepted) => void;
  const pending = new Promise<QueryAccepted>((resolve) => {
    accept = resolve;
  });
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === '/query/sources') return [{ id: '1', name: '库存' }];
    if (path.startsWith('/query/conversations?')) {
      return [
        { id: 'first-conversation', title: '第一段', latestRequestId: 'first' },
        { id: 'second-conversation', title: '第二段', latestRequestId: 'second' },
      ];
    }
    if (path.startsWith('/query/conversations/')) return [];
    if (path === '/query/requests' && options?.method === 'POST') return pending;
    return ended(path.split('/').at(-1)!);
  });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter(
    [
      {
        path: '/query',
        element: (
          <QueryWorkbench
            session={{
              userId: '7',
              username: 'fixture',
              displayName: '验收人',
              version: 1,
              mustChangePassword: false,
              permissionCodes: ['query.view', 'query.ask'],
              securityVersion: '1',
            }}
            onBack={vi.fn()}
            onLogout={vi.fn()}
            loggingOut={false}
          />
        ),
      },
    ],
    { initialEntries: ['/query?source=1&request=first'] },
  );
  render(
    <QueryClientProvider client={client}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );

  await screen.findByText('first原问题');
  const composer = screen.getByRole('textbox', { name: '输入问题' });
  fireEvent.change(composer, { target: { value: '请继续查询' } });
  fireEvent.click(screen.getByRole('button', { name: '发送问题' }));
  expect(screen.getByRole('group', { name: '正在提交的问数' })).toHaveTextContent('请继续查询');
  fireEvent.click(await screen.findByRole('button', { name: '第二段' }));
  await screen.findByText('second原问题');
  await act(async () => accept({ id: 'late' }));

  expect(router.state.location.search).toContain('request=second');
  expect(screen.getByText('second原问题')).toBeVisible();
  expect(screen.queryByRole('group', { name: '正在提交的问数' })).not.toBeInTheDocument();
  expect(needsLeaveConfirmation()).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: '第一段' }));
  await screen.findByText('first原问题');
  expect(composer).toHaveValue('');
});

/**
 * 源端状态未知时不能通过结果操作再派发。
 */
it('未知执行保留待核实反馈并隐藏重新查询入口', () => {
  render(
    <QueryAnswer
      row={{ ...ended('unknown'), state: 'TECHNICAL_FAILURE', executionState: 'UNKNOWN' }}
      onDownload={vi.fn()}
      onRequery={vi.fn()}
    />,
  );
  expect(screen.getByText('无法确认源端执行状态。')).toBeVisible();
  expect(screen.queryByRole('button', { name: /重新查询/ })).not.toBeInTheDocument();
});

/**
 * 说明尚在排队时，零值、带精度的负值和 SQL 空值按原快照分别呈现。
 */
it.each([
  ['0', '元', '本次查询的余额为 0 元。'],
  ['-9.250', '', '本次查询的余额为 -9.250。'],
  [null, '元', '余额暂无数据。'],
] as const)('单值首答保留原值 %s 和对应单位', (value, unit, expected) => {
  render(
    <QueryAnswer
      row={{
        ...ended('balance'),
        state: 'RESULT_DELIVERED',
        result: {
          ...series,
          columns: [{ name: 'value', label: '余额' }],
          rows: [[value]],
          unit,
          series: null,
        },
        explanation: { revision: 1, status: 'QUEUED', text: null },
      }}
      onDownload={vi.fn()}
    />,
  );
  expect(screen.getByRole('heading', { name: expected })).toBeVisible();
  expect(screen.getByText('说明排队中')).toBeVisible();
  expect(screen.getByRole('button', { name: '数据明细' })).toBeVisible();
});

/**
 * 解释失败保留原值，原始口径仍可从依据查看。
 */
it('解释失败仍显示原结果和查询依据，重试只触发解释动作', () => {
  const explain = vi.fn();
  const requery = vi.fn();
  render(
    <QueryAnswer
      row={{
        ...ended('delivered'),
        state: 'RESULT_DELIVERED',
        executionState: 'SUCCEEDED',
        result: {
          columns: [{ name: 'value', label: '可售库存' }],
          rows: [['85']],
          unit: '箱',
          scope: '按仓库当前可售数量统计。',
          truncated: false,
          dataUpdatedAt: null,
        },
        explanation: { revision: 1, status: 'FAILED', text: null },
      }}
      onDownload={vi.fn()}
      onRequery={requery}
      onExplainAgain={explain}
    />,
  );
  fireEvent.click(screen.getByRole('button', { name: '重试说明' }));
  expect(screen.getByRole('heading', { name: '本次查询的可售库存为 85 箱。' })).toBeVisible();
  const scope = screen.getByText('按仓库当前可售数量统计。');
  expect(scope).not.toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '查询依据' }));
  expect(scope).toBeVisible();
  expect(explain).toHaveBeenCalledOnce();
  expect(requery).not.toHaveBeenCalled();
});

/**
 * 未启用说明仍有原始金额及其操作，没有无效的说明重试入口。
 */
it('数据源未启用说明时保留金额和查询依据', () => {
  render(
    <QueryAnswer
      row={{
        ...ended('orders'),
        state: 'RESULT_DELIVERED',
        executionState: 'SUCCEEDED',
        result: {
          columns: [{ name: 'value', label: '订单金额' }],
          rows: [['40.00']],
          unit: '元',
          scope: '未支付且排除退款',
          truncated: false,
          dataUpdatedAt: null,
        },
        explanation: { revision: 1, status: 'UNAVAILABLE', text: null },
      }}
      onDownload={vi.fn()}
      onExplainAgain={vi.fn()}
    />,
  );
  expect(screen.getByRole('heading', { name: '本次查询的订单金额为 40.00 元。' })).toBeVisible();
  expect(screen.getByText('当前数据源未启用结果说明')).toBeVisible();
  expect(screen.queryByRole('button', { name: '重试说明' })).not.toBeInTheDocument();
  expect(screen.getByRole('button', { name: '查询依据' })).toBeVisible();
});

/**
 * 页面使用后端资格，而不是仅凭说明修订状态决定是否提供操作。
 */
it.each([
  ['UNAVAILABLE', '结果超过 20 行，无法生成说明', false],
  ['FAILED', '本次说明的可用处理预算已用完', false],
  ['STOPPED', '本次说明的重试次数已用完', false],
  ['NOT_GENERATED', '尚未生成结果说明', true],
] as const)('说明状态 %s 显示对应反馈及操作', (status, label, canGenerate) => {
  const explain = vi.fn();
  render(
    <QueryAnswer
      row={{
        ...ended('orders'),
        state: 'RESULT_DELIVERED',
        executionState: 'SUCCEEDED',
        result: {
          columns: [{ name: 'value', label: '订单金额' }],
          rows: [['40.00']],
          unit: '元',
          scope: '未支付且排除退款',
          truncated: false,
          dataUpdatedAt: null,
        },
        explanation: { revision: 1, status, text: null, blockedReason: canGenerate ? null : label },
      }}
      onDownload={vi.fn()}
      onExplainAgain={explain}
    />,
  );
  expect(screen.getByText(label)).toBeVisible();
  expect(screen.queryByRole('button', { name: '重试说明' })).not.toBeInTheDocument();
  if (canGenerate) {
    // 首次实际生成使用同一受控入口，文案反映此前未生成。
    fireEvent.click(screen.getByRole('button', { name: '生成说明' }));
    expect(explain).toHaveBeenCalledOnce();
  } else {
    // 后端返回限制时两种入口都隐藏。
    expect(screen.queryByRole('button', { name: '生成说明' })).not.toBeInTheDocument();
  }
});

/**
 * 单值结果生成完整答复后只显示一句，原值和口径可按需查看。
 */
it('单值结果只显示完整答复，同时保留明细和出处', () => {
  render(
    <QueryAnswer
      row={{
        ...ended('stock'),
        state: 'RESULT_DELIVERED',
        executionState: 'SUCCEEDED',
        executedAt: '2026-11-22T11:04:58Z',
        result: {
          columns: [{ name: 'value', label: '可售库存' }],
          rows: [['85']],
          unit: '箱',
          scope: '源库核对口径。',
          truncated: false,
          dataUpdatedAt: '2026-11-22T10:00:00Z',
        },
        evidence: { title: '库存口径', revision: 1, revisionId: 'r1', fragment: 0 },
        explanation: { revision: 1, status: 'COMPLETED', text: '实际可售库存 85 箱。' },
      }}
      onDownload={vi.fn()}
    />,
  );
  expect(screen.getByRole('heading', { name: '实际可售库存 85 箱。' })).toBeVisible();
  expect(screen.queryByText('本次查询的可售库存为 85 箱。')).not.toBeInTheDocument();
  const scope = screen.getByText('源库核对口径。');
  expect(scope).not.toBeVisible();
  const basis = screen.getByRole('button', { name: '查询依据' });
  // 辅助时间与工具行同级，图标仍有可访问名称。
  expect(basis).toHaveTextContent(/^$/);
  const executedAt = basis.closest('article')?.querySelector('time');
  expect(executedAt).toHaveAttribute('datetime', '2026-11-22T11:04:58Z');
  expect(executedAt?.parentElement).toContainElement(basis);
  expect(screen.queryByText(/查询于|数据更新/)).not.toBeInTheDocument();
  fireEvent.click(basis);
  expect(basis).toHaveAttribute('aria-expanded', 'true');
  expect(scope).toBeVisible();
  expect(screen.getByText('r1 · 片段 1')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '数据明细' }));
  expect(basis).toHaveAttribute('aria-expanded', 'false');
  expect(scope).not.toBeVisible();
  expect(screen.getByRole('table')).toBeVisible();
  expect(screen.getByRole('cell', { name: '85' })).toBeVisible();
});

/**
 * 范围文字先于图表，切换表格回看趋势时不重复播放。
 */
it('先显示区间极值，切回趋势图时保留完整绘制', () => {
  downloadBrowser();
  const summary =
    '有数据的日期中，单日净用电量最低为 -1.25 kWh（2026-11-22），最高为 0 kWh（2026-11-20）。';
  render(
    <QueryAnswer
      row={{
        ...ended('series'),
        state: 'RESULT_DELIVERED',
        executionState: 'SUCCEEDED',
        result: series,
        explanation: { revision: 1, status: 'COMPLETED', text: summary },
      }}
      onDownload={vi.fn()}
    />,
  );
  const result = within(screen.getByRole('article', { name: '查询结果' }));
  const chart = result.getByRole('img', { name: '净用电量趋势图' });
  expect(
    result.getByText(summary).compareDocumentPosition(chart) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
  expect(chart.querySelector('canvas[data-trend-entry]')).toBeInTheDocument();
  fireEvent.click(result.getByText('表格'));
  expect(result.getByRole('cell', { name: '-1.25' })).toBeVisible();
  fireEvent.click(result.getByText('趋势图'));
  expect(result.getByRole('img').querySelector('canvas[data-trend-entry]')).not.toBeInTheDocument();
});

/**
 * 知识答复按原文和正式引用展示，禁止呈现仅适用于查询结果的动作。
 */
it('知识答复只展示正式章节，不提供 SQL 和结果操作', () => {
  // 原文按纯文本显示，章节从一开始编号。
  render(
    <QueryAnswer
      row={{
        ...ended('quote'),
        state: 'KNOWLEDGE_DELIVERED',
        knowledge: '<b>完成日</b>',
        evidence: { title: '时效定义', revision: 3, revisionId: '4', fragment: 0 },
      }}
      onDownload={vi.fn()}
    />,
  );
  const answer = screen.getByRole('article', { name: '知识答复' });
  expect(within(answer).getByText('<b>完成日</b>')).toBeVisible();
  expect(within(answer).getByText(/时效定义 · 第 3 版 · 第 1 节/)).toBeVisible();
  expect(within(answer).queryByRole('button')).not.toBeInTheDocument();
});

/**
 * 混合问题同时保留可核对的实查数值和同一授权快照的章节。
 */
it('混合问题同时展示实查数据和已核权的章节', () => {
  // 合计与文档来自同一快照，不使用结果解释代替原文。
  render(
    <QueryAnswer
      row={{
        ...ended('both'),
        state: 'RESULT_DELIVERED',
        result: { ...series, series: null },
        executionState: 'SUCCEEDED',
        knowledge: '完成日采用业务时区',
        evidence: { title: '时效定义', revision: 3, revisionId: '4', fragment: 1 },
      }}
      onDownload={vi.fn()}
    />,
  );
  const answer = screen.getByRole('article', { name: '查询结果' });
  expect(within(answer).getByText('完成日采用业务时区')).toBeVisible();
  expect(within(answer).getByText(/时效定义 · 第 3 版 · 第 2 节/)).toBeVisible();
});
