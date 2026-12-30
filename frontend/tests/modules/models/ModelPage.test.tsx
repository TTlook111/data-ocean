import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import { MemoryRouter } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { ModelPage } from '../../../src/modules/models/ModelPage';

// 保留真实选择器和确认框，使用受控响应核对请求发生的时机。
vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

// 页面以有模型分配权限的验收角色进入。
vi.mock('../../../src/shared/session', () => ({ useSession: () => ({}), allowed: () => true }));

/**
 * 使用独立缓存挂载模型页，关闭动画以便稳定检查确认框内容。
 */
function renderModels(path = '/models?tab=nodes') {
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <ConfigProvider locale={zhCN} theme={{ token: { motion: false } }}>
      {/* 与正式页面相同的浮层上下文可保留确认行为。 */}
      <App>
        <QueryClientProvider client={cache}>
          <MemoryRouter initialEntries={[path]}>
            <ModelPage />
          </MemoryRouter>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
}

/**
 * 编辑已有模型时，超时不能自动回落到旧值或取整后保存。
 */
it('调用超时保留越界输入，纠正后使用合法上限保存', async () => {
  const row = {
    // 模拟已有模型配置，沿用已有凭据。
    id: '17',
    version: 1,
    name: '测试模型',
    protocol: 'OPENAI_CHAT_COMPLETIONS',
    modelName: 'model',
    endpoint: 'https://example.com/v1',
    timeoutSeconds: 60,
    enabled: true,
  };
  const save = vi.fn();
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url.startsWith('/models?')) return { items: [row], pageNum: 1, pageSize: 10, total: 1 };
    if (options?.method === 'PUT') {
      // 记录最终请求，不调用外部提供方。
      save(options.body);
      return row;
    }
    return null;
  });
  renderModels('/models');
  fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));
  fireEvent.click(await screen.findByRole('button', { name: /编\s*辑/ }));
  const timeout = await screen.findByRole('spinbutton', { name: /调用超时/ });
  fireEvent.change(timeout, { target: { value: '121' } });
  fireEvent.blur(timeout);
  expect(timeout).toHaveDisplayValue('121');
  expect(await screen.findByText('请输入 1～120 的整数')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '保存模型' }));
  await waitFor(() => expect(timeout).toHaveFocus());
  expect(save).not.toHaveBeenCalled();
  fireEvent.change(timeout, { target: { value: '120' } });
  fireEvent.click(screen.getByRole('button', { name: '保存模型' }));
  await waitFor(() =>
    expect(save).toHaveBeenCalledWith(expect.objectContaining({ timeoutSeconds: 120 })),
  );
});

/**
 * 节点缺少接通状态时，不能凭节点名称开放分配。
 */
it('接通状态缺失时不显示模型选择器', async () => {
  vi.mocked(api).mockImplementation(async (url) => {
    // 提供可选模型，排除目录为空导致无法分配的情况。
    if (url === '/models/options') {
      return [{ id: '1', name: '生成模型', protocol: 'OPENAI_CHAT_COMPLETIONS', enabled: true }];
    }
    if (url === '/models/nodes') {
      // 表说明生成通常有独立调用，本次响应没有确认接通。
      return [{ code: 'table-description', capability: 'GENERATION', modelId: null, version: 1 }];
    }
    throw new Error(url);
  });
  renderModels();
  expect(await screen.findByText('表说明生成')).toBeVisible();
  expect(screen.queryByRole('combobox', { name: '为表说明生成分配模型' })).toBeNull();
});

/**
 * 选择和取消都不产生分配请求，确认后才提交选中模型及原并发版本。
 */
it.each([
  ['intent', '问题理解', '1', '原生成模型', 'COHERE_RERANK'],
  ['question-suggestion', '标准题建议', null, '未分配', 'COHERE_RERANK'],
  ['history-summary', '历史对话摘要', null, '未分配', 'COHERE_RERANK'],
  ['rag-rerank', '候选知识重排', null, '未分配', 'COHERE_RERANK'],
  ['rag-rerank', '候选知识重排', null, '未分配', 'JSON_RERANK'],
] as const)('%s 确认后更新模型', async (node, label, initial, previousName, protocol) => {
  const capability = node === 'rag-rerank' ? 'RERANK' : 'GENERATION';
  const modelName = node === 'rag-rerank' ? '新重排模型' : '新生成模型';
  let selected: string | null = initial;
  let version = 3;
  const save = vi.fn(
    ({
      modelId,
    }: {
      /** 预期提交的节点目标模型。 */
      modelId: string;
    }) => {
      // 模拟服务端写入后提供新的分配快照。
      selected = modelId;
      version += 1;
      return true;
    },
  );
  vi.mocked(api).mockImplementation(async (url, options) => {
    // 确认框的前后状态及写入记录由各自的正式接口提供。
    if (url === '/models/nodes') {
      return [
        { code: node, connected: true, capability, modelId: selected, version },
        {
          code: 'feedback-similarity',
          connected: false,
          capability: 'EMBEDDING',
          modelId: null,
          version: 1,
        },
      ];
    }
    if (url === '/models/options') {
      return [
        { id: '1', name: '原生成模型', protocol: 'OPENAI_CHAT_COMPLETIONS', enabled: true },
        { id: '2', name: '新生成模型', protocol: 'OPENAI_CHAT_COMPLETIONS', enabled: true },
        { id: '3', name: '新重排模型', protocol, enabled: true },
      ];
    }
    if (url === `/models/nodes/${node}` && options?.method === 'PUT') {
      return save(
        options.body as {
          /** 保存请求携带的目标模型编号。 */
          modelId: string;
        },
      );
    }
    throw new Error(`未预期的验收接口 ${url}`);
  });
  renderModels();

  const picker = await screen.findByRole('combobox', { name: `为${label}分配模型` });
  await waitFor(() => expect(picker).toBeEnabled());
  // 打开下拉框之前即可得知保存时机。
  expect(screen.getByRole('columnheader', { name: '分配模型（确认后保存）' })).toBeVisible();
  expect(screen.getByText('暂无独立调用')).toBeInTheDocument();
  expect(
    screen.queryByRole('combobox', { name: '为反馈问题向量化分配模型' }),
  ).not.toBeInTheDocument();
  // 只检查选择器的展示值，避开组件为读屏保留的重复文本。
  const displayedModel = picker.closest('.ant-select')?.querySelector('.ant-select-content');
  fireEvent.mouseDown(picker);
  fireEvent.click(
    await screen.findByText(modelName, { selector: '.ant-select-item-option-content' }),
  );
  let confirmation = within(await screen.findByRole('dialog'));
  expect(confirmation.getByText(previousName)).toBeInTheDocument();
  expect(confirmation.getByText(modelName)).toBeInTheDocument();
  expect(displayedModel).toHaveTextContent(previousName);
  expect(displayedModel).not.toHaveTextContent(modelName);
  expect(save).not.toHaveBeenCalled();
  fireEvent.click(await confirmation.findByRole('button', { name: /取\s*消/u }));
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  expect(save).not.toHaveBeenCalled();
  expect(displayedModel).toHaveTextContent(previousName);

  fireEvent.mouseDown(picker);
  fireEvent.click(
    await screen.findByText(modelName, { selector: '.ant-select-item-option-content' }),
  );
  confirmation = within(await screen.findByRole('dialog'));
  fireEvent.click(await confirmation.findByRole('button', { name: '确认分配' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  expect(save).toHaveBeenCalledExactlyOnceWith({
    modelId: node === 'rag-rerank' ? '3' : '2',
    version: 3,
  });
  expect(displayedModel).toHaveTextContent(modelName);
});

/**
 * 另一位管理员先提交后，保留有效目标并重新确认；已达到目标或目标失效时不再写入。
 */
it.each(['可继续', '已分配', '已停用', '回读失败'])('分配冲突后的目标状态为%s', async (state) => {
  const writes: unknown[] = [];
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url === '/models/nodes/intent') {
      // 第一次提交与管理员的并发修改冲突。
      writes.push(options?.body);
      if (writes.length === 1) throw new ApiError(409001, '内容已变化，请重新读取并核对');
      return true;
    }
    if (url === '/models/nodes') {
      // 失败回读不允许继续使用查询缓存里的旧版本。
      if (writes.length && state === '回读失败') throw new Error('无法读取节点');
      const modelId =
        writes.length === 0 ? '1' : writes.length > 1 || state === '已分配' ? '2' : '3';
      return [
        {
          code: 'intent',
          connected: true,
          capability: 'GENERATION',
          version: 3 + writes.length,
          modelId,
        },
      ];
    }
    if (url === '/models/options') {
      // 只模拟相同能力的模型，第二项有可能在核对期间停用。
      return ['原模型', '目标模型', '他人新分配'].map((name, index) => ({
        id: String(index + 1),
        name,
        protocol: 'OPENAI_CHAT_COMPLETIONS',
        enabled: !(writes.length && index === 1 && state === '已停用'),
      }));
    }
    throw new Error(url);
  });
  renderModels();
  const picker = await screen.findByRole('combobox', { name: '为问题理解分配模型' });
  await waitFor(() => expect(picker).toBeEnabled());
  fireEvent.mouseDown(picker);
  fireEvent.click(
    await screen.findByText('目标模型', { selector: '.ant-select-item-option-content' }),
  );
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(dialog.getByRole('button', { name: '确认分配' }));
  if (state === '可继续') {
    // 新版本只在用户再次明确确认后发出。
    await waitFor(() => {
      // 弹窗入场期间内容可能已挂载，等到新旧分配和核对提示都实际可见。
      expect(dialog.getByText('他人新分配')).toBeVisible();
      expect(dialog.getByText('目标模型')).toBeVisible();
      expect(dialog.getByText(/请重新核对/)).toBeVisible();
    });
    expect(writes).toEqual([{ modelId: '2', version: 3 }]);
    const confirm = dialog.getByRole('button', { name: '确认分配' });
    await waitFor(() => expect(confirm).toBeEnabled());
    fireEvent.click(confirm);
  }
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(writes).toEqual(
    state === '可继续'
      ? [
          { modelId: '2', version: 3 },
          { modelId: '2', version: 4 },
        ]
      : [{ modelId: '2', version: 3 }],
  );
});

/** 不同修订独立读取，未知响应与可确认的通过不能相互替代。 */
it('模型列表读取中断可重试，最近连接测试仅更新所选修订', async () => {
  const row = {
    id: '23',
    version: 2,
    revisionId: '119',
    revision: 4,
    name: '核对模型',
    enabled: true,
    timeoutSeconds: 45,
    protocol: 'OPENAI_CHAT_COMPLETIONS',
    modelName: 'test',
    endpoint: 'https://example.org/v1',
  };
  const list = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '暂不可用'))
    .mockResolvedValue({ items: [row], total: 23, pageNum: 1, pageSize: 10 });
  const check = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '读取中断'))
    .mockResolvedValueOnce({ passed: false, failureCode: 'MODEL_RESULT_UNKNOWN' })
    .mockResolvedValue({ passed: true });
  vi.mocked(api).mockImplementation(async (path, options) =>
    path.startsWith('/models?') ? list(decodeURIComponent(path)) : check(path, options?.method),
  );
  renderModels('/models');
  const click = async (name: string | RegExp) =>
    fireEvent.click(await screen.findByRole('button', { name }));
  await click('重新加载');
  await screen.findByText(row.name);
  fireEvent.click(screen.getByText('2'));
  await waitFor(() => expect(list.mock.calls.at(-1)![0]).toContain('pageNum=2'));
  const input = screen.getByLabelText('配置名称');
  fireEvent.change(input, { target: { value: ' 核对 ' } });
  await click(/查\s*询/);
  await waitFor(() => expect(list.mock.calls.at(-1)![0]).toContain('keyword=核对'));
  expect(list.mock.calls.at(-1)![0]).toContain('pageNum=1');
  await click(/重\s*置/);
  expect(input).toHaveValue('');
  await click('查看详情');
  await screen.findByText('读取失败');
  await click('测试连接');
  await screen.findByText(/未收到可确认的响应/);
  await click('测试连接');
  await screen.findByText('通过');
  expect(check.mock.calls).toEqual(
    [undefined, 'POST', 'POST'].map((method) => ['/models/23/connection-tests/119', method]),
  );
  fireEvent.click(screen.getAllByRole('button', { name: /关\s*闭/ }).at(-1)!);
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
});

it.each([true, false])('模型启停需要确认，冲突未完成时保留原详情 %s', async (enabled) => {
  const row = {
    id: '23',
    version: 3,
    revisionId: '120',
    revision: 5,
    name: '审核模型',
    enabled,
    timeoutSeconds: 20,
    protocol: 'JSON_RERANK',
    modelName: 'sample',
    endpoint: 'https://example.org/model',
  };
  const action = enabled ? /停\s*用/ : /恢\s*复/;
  const save = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(409001, '请重新核对配置'))
    .mockResolvedValue(true);
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.endsWith('/state')) return save(options?.body);
    if (path.includes('connection-tests')) return null;
    return { items: [row], pageNum: 1, pageSize: 10, total: 1 };
  });
  renderModels('/models');
  fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));
  const detail = within(await screen.findByRole('dialog'));
  if (!enabled) expect(detail.getByText('测试连接').closest('button')).toBeDisabled();
  const confirm = async (cancel = false) => {
    fireEvent.click(detail.getByRole('button', { name: action }));
    const dialogs = await screen.findAllByRole('dialog');
    const modal = within(dialogs.at(-1)!);
    fireEvent.click(await modal.findByRole('button', { name: cancel ? /取\s*消/ : action }));
    await waitFor(() => expect(screen.queryAllByRole('dialog').length).toBeLessThan(2));
  };
  await confirm(true);
  expect(save).not.toHaveBeenCalled();
  await confirm();
  await waitFor(() => expect(save).toHaveBeenCalledOnce());
  expect(detail.getByText('测试连接')).toBeInTheDocument();
  await confirm();
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(save.mock.calls).toEqual([
    [{ enabled: !enabled, version: 3 }],
    [{ enabled: !enabled, version: 3 }],
  ]);
});

it('节点选项中断后同时重载，搜索与重置不发起分配', async () => {
  const options = vi
    .fn()
    .mockRejectedValueOnce(new ApiError(503001, '选项中断'))
    .mockResolvedValue([]);
  const nodes = vi.fn().mockResolvedValue(
    ['intent', 'rag-rerank'].map((code) => ({
      code,
      connected: true,
      modelId: null,
      version: 1,
      capability: code === 'intent' ? 'GENERATION' : 'RERANK',
    })),
  );
  vi.mocked(api).mockImplementation(async (path) =>
    path === '/models/nodes' ? nodes() : options(),
  );
  renderModels();
  fireEvent.click(await screen.findByRole('button', { name: '重新加载' }));
  await screen.findByText('问题理解');
  const input = screen.getByLabelText('节点名称或用途');
  fireEvent.change(input, { target: { value: 'RERANK' } });
  fireEvent.click(screen.getByRole('button', { name: /查\s*询/ }));
  await waitFor(() => expect(screen.queryByText('问题理解')).toBeNull());
  expect(screen.getByText('候选知识重排')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: /重\s*置/ }));
  expect(input).toHaveValue('');
  await screen.findByText('问题理解');
  expect(nodes).toHaveBeenCalledTimes(2);
  expect(options).toHaveBeenCalledTimes(2);
});

it('新建时切换重排协议，错误服务地址不可提交，修正后能从保存失败恢复', async () => {
  const save = vi.fn().mockRejectedValueOnce(new ApiError(409001, '重名')).mockResolvedValue({});
  vi.mocked(api).mockImplementation(async (_, options) =>
    options?.method === 'POST'
      ? save(options.body)
      : { items: [], pageNum: 1, pageSize: 10, total: 0 },
  );
  renderModels('/models');
  fireEvent.click(await screen.findByText('新增模型'));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.mouseDown(dialog.getByLabelText('模型类型'));
  fireEvent.click(await screen.findByText('Rerank'));
  fireEvent.mouseDown(dialog.getByLabelText('接口格式'));
  fireEvent.click(
    await screen.findByText('通用 JSON Rerank', { selector: '.ant-select-item-option-content' }),
  );
  await dialog.findByLabelText('完整接口 URL');
  const fill = (name: string, value: string) =>
    fireEvent.change(dialog.getByLabelText(name), { target: { value } });
  fill('配置名称', '候选重排');
  fill('模型名称', 'fixture');
  fill('访问凭据', 'synthetic-only');
  fill('完整接口 URL', 'http://example.org/rerank');
  const submit = dialog.getByRole('button', { name: '保存模型' });
  fireEvent.click(submit);
  await dialog.findByText('请输入 HTTPS 服务地址');
  expect(save).not.toHaveBeenCalled();
  fill('完整接口 URL', 'https://example.org/rerank');
  fireEvent.click(submit);
  await waitFor(() => expect(save).toHaveBeenCalledOnce());
  await waitFor(() => expect(submit).toBeEnabled());
  fill('配置名称', '另一配置');
  fireEvent.click(submit);
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(save.mock.calls[1][0]).toMatchObject({
    protocol: 'JSON_RERANK',
    name: '另一配置',
    endpoint: 'https://example.org/rerank',
  });
});
