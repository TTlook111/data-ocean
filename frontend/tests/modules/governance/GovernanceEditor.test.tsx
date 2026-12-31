import { App, ConfigProvider } from 'antd';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, ApiError, mutation } from '../../../src/shared/api';
import { GovernanceEditor } from '../../../src/modules/governance/GovernanceEditor';
import { allowed } from '../../../src/shared/session';
import type { Item } from '../../../src/modules/governance/types';
import { controlAccessibility } from '../../../src/shared/controlAccessibility';

vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

vi.mock('../../../src/shared/session', () => ({
  useSession: () => ({}),
  allowed: vi.fn(() => false),
}));

/**
 * 固定打开时的表说明，模拟另一位编辑者先保存而产生的版本冲突。
 */
const original: Item = {
  target: { objectId: '1', kind: 'TABLE', targetId: '1' },
  itemId: '2',
  version: 1,
  structureBasis: { snapshotId: '3', objectRevisionId: '4' },
  state: 'DRAFT',
  pendingReview: false,
  currentRevision: {
    revisionId: '5',
    revision: 1,
    content: { purpose: '原用途', rowGrain: '原粒度' },
    origin: 'MANUAL',
    evidenceRefs: [],
  },
  latestConfirmation: null,
  gaps: [],
  impacts: [],
  blocked: false,
  availability: 'AVAILABLE',
  displayName: '商品',
  sourceComment: null,
  actions: {
    canEdit: true,
    canSuggest: false,
    canConfirm: false,
    canSupplement: false,
    canForbid: false,
    canAcknowledgeRemoval: false,
  },
};

// 为对话框提供与当前表条目一致的目录信息。
const object = { sourceName: '商品库', qualifiedName: 'products' };

/** 保留实际路由的离开保护和组件库对话框。 */
function renderEditor(item: Item, next?: () => void, cache = new QueryClient()) {
  const router = createMemoryRouter([
    {
      path: '/',
      element: (
        <GovernanceEditor
          object={object}
          item={item}
          source="7"
          path="/fixture/item"
          name="商品"
          next={next}
        />
      ),
    },
  ]);
  render(
    <ConfigProvider
      {...controlAccessibility}
      button={{ autoInsertSpace: false }}
      theme={{ token: { motion: false } }}
    >
      <App>
        <QueryClientProvider client={cache}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return router;
}

/**
 * 并发重读只接收未编辑字段的变化，同一字段的冲突留给用户核对。
 */
it.each([false, true])('重读并发版本时保护已有改动（同字段冲突：%s）', async (overlap) => {
  const writing = vi.mocked(mutation);
  writing.mockReset();
  writing.mockRejectedValueOnce(new ApiError(409001, '条目版本已变化')).mockResolvedValue({});
  vi.mocked(api).mockResolvedValue({
    ...original,
    version: 2,
    currentRevision: {
      ...original.currentRevision,
      content: { purpose: overlap ? '他人用途' : '原用途', rowGrain: '他人粒度' },
    },
  });
  renderEditor(original);

  fireEvent.change(screen.getByLabelText('业务用途'), { target: { value: '我的用途' } });
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
  fireEvent.click(await screen.findByRole('button', { name: '重新读取版本' }));
  if (overlap) {
    // 同字段冲突等待用户确认，后台更新不能静默获得新版本。
    expect(await screen.findByRole('dialog')).toHaveTextContent('他人用途');
    expect(screen.getByLabelText('一行代表什么')).toHaveValue('原粒度');
    fireEvent.click(screen.getByRole('button', { name: '保留我的修改' }));
  }

  await waitFor(() => expect(screen.getByLabelText('一行代表什么')).toHaveValue('他人粒度'));
  expect(screen.getByLabelText('业务用途')).toHaveValue('我的用途');
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
  expect(writing.mock.lastCall?.[2]).toMatchObject({
    precondition: { expectedVersion: 2 },
    draft: { content: { purpose: '我的用途', rowGrain: '他人粒度' } },
  });
});

/**
 * 已确认的条目回读与列表刷新独立完成，列表未就绪时也应允许切换。
 */
it('确认前保护真实修改，回读完成后不再用列表刷新拦截离开', async () => {
  const cache = new QueryClient();
  let finish!: () => void;
  const progress = new Promise<void>((resolve) => {
    // 故意推迟进度列表，保留确认状态已显示而其他请求仍在途的窗口。
    finish = resolve;
  });
  vi.spyOn(cache, 'invalidateQueries').mockReturnValue(progress);
  vi.mocked(mutation).mockResolvedValue({});
  vi.mocked(api).mockResolvedValue({
    ...original,
    version: 2,
    state: 'CONFIRMED',
    currentRevision: { ...original.currentRevision, content: { purpose: '统计在途量' } },
  });
  const router = renderEditor(
    { ...original, actions: { ...original.actions, canConfirm: true } },
    undefined,
    cache,
  );
  fireEvent.change(screen.getByLabelText('业务用途'), { target: { value: '统计在途量' } });
  await act(async () => {
    // 确认前的真实修改仍然应当阻止切换。
    await router.navigate('/?tab=columns');
  });
  expect(await screen.findByRole('dialog')).toHaveTextContent('有未保存的修改');
  fireEvent.click(screen.getByRole('button', { name: '继续编辑' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  fireEvent.click(screen.getByRole('button', { name: '确认治理' }));
  await screen.findByText('已确认');
  await act(async () => {
    // 已经从服务端读回，第二次点击不应被吞掉，也不能再报未保存。
    await router.navigate('/?tab=columns');
  });
  expect(router.state.location.search).toBe('?tab=columns');
  expect(screen.queryByRole('dialog')).toBeNull();
  await act(async () => {
    // 结束缓存更新，验证迟到的响应不会再次改变目标页。
    finish();
    await progress;
  });
  expect(router.state.location.search).toBe('?tab=columns');
});

/**
 * 确认后读取服务端状态，将焦点交给已有的下一项入口。
 */
it('确认回读后保留当前内容并聚焦下一待处理项', async () => {
  const next = vi.fn();
  vi.mocked(mutation).mockReset();
  vi.mocked(mutation).mockResolvedValue({});
  vi.mocked(api).mockResolvedValue({
    ...original,
    version: 2,
    state: 'CONFIRMED',
    actions: { ...original.actions, canConfirm: false, canEdit: false },
  });
  renderEditor({ ...original, actions: { ...original.actions, canConfirm: true } }, next);

  const confirm = screen.getByRole('button', { name: '确认治理' });
  confirm.focus();
  fireEvent.click(confirm);
  const nextEntry = await screen.findByRole('button', { name: '下一待处理项' });
  await waitFor(() => expect(nextEntry).toHaveFocus());
  expect(screen.getByText('已确认')).toBeVisible();
  expect(next).not.toHaveBeenCalled();
  fireEvent.click(nextEntry);
  expect(next).toHaveBeenCalledTimes(1);
});

/**
 * 空编码表不能算成已确认，疑点优先于不适用，修改后不沿用保存前的核对结果。
 */
it('核对按同版修订逐项显示，保留疑点和真实物理键', async () => {
  const saved = original.currentRevision!;
  const column: Item = {
    ...original,
    state: 'CONFIRMED',
    target: { objectId: '1', kind: 'COLUMN', targetId: '6' },
    physical: { primaryKey: ['site', 'id'], uniqueKeys: [['code', 'edition']], nullable: false },
    currentRevision: {
      ...saved,
      content: { fieldRole: 'IDENTIFIER', meaning: '档案编号', valueMappings: [] },
    },
    gaps: [{ gapId: '11', contentPath: 'unit', state: 'OPEN', question: '是否按份计量' }],
  };
  vi.mocked(api)
    .mockReset()
    .mockResolvedValue({
      revisionId: saved.revisionId,
      missing: ['businessName'],
      notApplicable: ['unit', 'nullMeaning'],
    });
  renderEditor(column);
  expect(screen.getByText('唯一索引 code + edition')).toBeVisible();
  expect(screen.getByText('主键 site + id')).toBeVisible();
  expect(screen.getByText('是否按份计量')).toBeVisible();
  expect(api).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText('逐项核对'));
  const row = await screen.findByText('编码与含义', { selector: 'dt' });
  expect(row.parentElement).toHaveTextContent('未填写');
  expect(screen.getByText('业务含义', { selector: 'dt' }).parentElement).toHaveTextContent(
    '已确认',
  );
  expect(screen.getByText('单位', { selector: 'dt' }).parentElement).toHaveTextContent('待核清');
  expect(screen.getByText('空值含义', { selector: 'dt' }).parentElement).toHaveTextContent(
    '不适用',
  );
  expect(screen.getByText('业务名称', { selector: 'dt' }).parentElement).toHaveTextContent(
    '待补充',
  );
  fireEvent.click(screen.getByRole('button', { name: '显示其他项' }));
  fireEvent.click(screen.getByRole('button', { name: '添加编码' }));
  expect(screen.getByText('保存修改后可核对新修订')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '移除编码 1' }));
  // 还原为空表后没有未保存差异，重新显示当前修订的核对记录。
  expect(await screen.findByText('编码与含义', { selector: 'dt' })).toBeVisible();
});

/** 请求失败可以重新核对，过期的修订只能提示刷新，不能挪用新状态。 */
it('核对失败重试后仍拒绝混用其他修订', async () => {
  vi.mocked(api)
    .mockReset()
    .mockRejectedValueOnce(new Error('不可用'))
    .mockResolvedValueOnce({ revisionId: '6', missing: [], notApplicable: [] })
    .mockResolvedValue({ ...original, version: 2 });
  renderEditor(original);
  fireEvent.click(screen.getByText('逐项核对'));
  fireEvent.click(await screen.findByRole('button', { name: '核对失败，重试' }));
  fireEvent.click(await screen.findByRole('button', { name: '修订已变化，重新读取' }));
  await waitFor(() =>
    expect(vi.mocked(api).mock.calls.some(([path]) => path === '/fixture/item')).toBe(true),
  );
  expect(screen.queryByText('待补充')).toBeNull();
});

/**
 * 用户取消时已经发出的核对响应不能再打开危险操作窗口。
 */
it('取消禁止操作后忽略迟到的影响预览', async () => {
  let finish!: (result: object) => void;
  const receipt = new Promise<object>((resolve) => {
    finish = resolve;
  });
  vi.mocked(api).mockReset().mockReturnValue(receipt);
  vi.mocked(mutation).mockReset();
  renderEditor({ ...original, actions: { ...original.actions, canForbid: true } });
  fireEvent.click(screen.getByText('禁止使用'));
  const reason = await screen.findByLabelText('禁止原因');
  fireEvent.change(reason, { target: { value: '查明范围前暂停' } });
  fireEvent.click(screen.getByRole('button', { name: '核对影响' }));
  await waitFor(() => expect(api).toHaveBeenCalledOnce());
  fireEvent.click(screen.getByRole('button', { name: '取消' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  await act(async () => {
    finish({ changes: [], affected: [], warnings: [], reviewToken: 'old' });
    await receipt;
  });
  expect(screen.queryByText('确认禁止')).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 有效预检只允许用户明确提交一次与当前输入一致的禁止决定。
 */
it('核对禁止原因后提交原版本与核对凭据', async () => {
  vi.mocked(api)
    .mockReset()
    .mockResolvedValueOnce({
      changes: [],
      affected: [],
      warnings: ['停止使用'],
      reviewToken: 'verified',
    })
    .mockResolvedValue({ ...original, blocked: true });
  vi.mocked(mutation).mockReset().mockResolvedValue({ targetId: '2' });
  renderEditor({ ...original, actions: { ...original.actions, canForbid: true } });
  fireEvent.click(screen.getByText('禁止使用'));
  fireEvent.change(await screen.findByLabelText('禁止原因'), { target: { value: '  核对范围  ' } });
  fireEvent.click(screen.getByRole('button', { name: '核对影响' }));
  await screen.findByText('停止使用');
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '确认禁止' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/fixture/item/usage-control',
      'POST',
      {
        action: 'FORBID',
        expectedVersion: 1,
        proposal: { reason: '核对范围' },
        reviewToken: 'verified',
      },
      'governance.forbid',
      expect.any(String),
    ),
  );
  await waitFor(() => expect(screen.queryByRole('button', { name: '禁止使用' })).toBeNull());
});

/**
 * 网络失败后重试完全相同的问题复用编号，修改问题后必须生成不同命令。
 */
it('核对问题的重试编号只随实际提交内容变化', async () => {
  vi.mocked(api).mockReset().mockResolvedValue(original);
  vi.mocked(mutation)
    .mockReset()
    .mockRejectedValueOnce(new Error('第一次响应中断'))
    .mockRejectedValueOnce(new Error('第二次响应中断'))
    .mockResolvedValueOnce({ targetId: '2' });
  renderEditor({ ...original, actions: { ...original.actions, canSupplement: true } });
  fireEvent.click(screen.getByText('要求补充'));
  const dialog = within(await screen.findByRole('dialog', { name: '要求补充' }));
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: '待补充业务内容' }));
  fireEvent.click(
    await screen.findByText('业务用途', { selector: '.ant-select-item-option-content' }),
  );
  const reason = dialog.getByLabelText('待核对问题');
  const submit = dialog.getByRole('button', { name: '记录问题' });
  fireEvent.change(reason, { target: { value: '是否包含撤回记录' } });
  fireEvent.click(submit);
  await screen.findByText('第一次响应中断');
  fireEvent.click(submit);
  await screen.findByText('第二次响应中断');
  fireEvent.change(reason, { target: { value: '是否包含历史记录' } });
  fireEvent.click(submit);
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(3));
  const [first, retry, changed] = vi.mocked(mutation).mock.calls;
  expect(first).toEqual(retry);
  expect(changed[4]).not.toBe(first[4]);
  expect(changed[2]).toMatchObject({ question: '是否包含历史记录', contentPath: 'purpose' });
});

/**
 * 从真实生成入口返回固定条目的建议，缺项和冲突只作核对。
 */
async function generate(mode: 'same' | 'other' | 'withheld') {
  const target = { objectId: '1', kind: 'COLUMN' as const, targetId: '7' };
  const column: Item = {
    ...original,
    target,
    displayName: 'code',
    currentRevision: { ...original.currentRevision!, content: { meaning: '人工说明' } },
    actions: { ...original.actions, canSuggest: true },
  };
  const suggestion = {
    suggestionId: '90',
    content: {
      businessName: '测点编号',
      meaning: '测点标识',
      valueMappings: [{ code: '01', meaning: '正常', queryAliases: '已启用' }],
    },
    issues: {
      usageRule: 'CONFLICT',
      nullMeaning: 'MISSING_EVIDENCE',
      unit: 'NOT_APPLICABLE',
      format: 'CONFIRMED',
    },
  };
  vi.mocked(api)
    .mockReset()
    .mockImplementation(async (url) => {
      if (url.endsWith('/generation-preview'))
        return {
          reviewToken: 'approved',
          notes: [{ noteId: '11', title: '采集规则', revision: 7 }],
        };
      if (url.endsWith('/generations/request'))
        return {
          requestId: 'request',
          state: 'SUCCEEDED',
          targets: [
            {
              requestId: 'request',
              target: mode === 'other' ? { ...target, objectId: '9' } : target,
              state: 'SUCCEEDED',
              suggestion: mode === 'withheld' ? null : suggestion,
            },
          ],
        };
      return column;
    });
  vi.mocked(mutation)
    .mockReset()
    .mockResolvedValueOnce({ requestId: 'request' })
    .mockResolvedValue({ targetId: '7' });
  renderEditor(column);
  fireEvent.click(screen.getByRole('button', { name: '生成 AI 建议' }));
  await screen.findByText('采集规则');
  fireEvent.click(screen.getByRole('button', { name: '生成建议' }));
}

/**
 * 人工说明和编码映射都需要主动勾选，未勾选的建议不能覆盖当前定义。
 */
it('只填入勾选的生成字段，不自动采纳人工字段或确认草稿', async () => {
  await generate('same');
  const diff = within(await screen.findByRole('table', { name: 'AI 建议对比' }));
  expect(diff.getByRole('checkbox', { name: '业务名称' })).toBeChecked();
  expect(diff.getByRole('checkbox', { name: '业务含义' })).not.toBeChecked();
  const mappings = diff.getByRole('checkbox', { name: '编码与含义' });
  expect(mappings).not.toBeChecked();
  expect(diff.getByText('01 · 正常 · 已启用')).toBeInTheDocument();
  for (const status of ['资料冲突', '缺少依据', '沿用已确认', '不适用']) {
    // 不同状态各自保留，不可代替真实输入值。
    expect(screen.getByText(status)).toBeInTheDocument();
  }
  fireEvent.click(mappings);
  fireEvent.click(screen.getByRole('button', { name: '填入草稿' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(screen.getByLabelText('业务名称')).toHaveValue('测点编号');
  expect(screen.getByLabelText('业务含义')).toHaveValue('人工说明');
  expect(mutation).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(2));
  const [path, method, body] = vi.mocked(mutation).mock.calls[1];
  expect([path, method]).toEqual(['/fixture/item/draft', 'PUT']);
  expect(body).toMatchObject({
    draft: {
      content: { businessName: '测点编号', meaning: '人工说明' },
      suggestionSelection: { suggestionId: '90', contentPaths: ['businessName', 'valueMappings'] },
    },
  });
});

/**
 * 生成结束后的对象身份和当前权限都必须匹配，失败时不能永久显示生成中。
 */
it.each(['other', 'withheld'] as const)('生成结果 %s 时不能显示未获准的对比', async (mode) => {
  await generate(mode);
  await screen.findByText(
    mode === 'other' ? '本次生成结果与当前条目不匹配' : '当前权限无法查看生成结果',
  );
  expect(screen.queryByRole('table', { name: 'AI 建议对比' })).toBeNull();
  expect(screen.queryByText('正在生成字段解释')).toBeNull();
  expect(screen.getByRole('button', { name: '完成' })).toBeEnabled();
});

/** 旧版与新版资料按影响快照回看，人工移除最后一条引用时明确提交空集合。 */
it('核对资料差异、结构变化和疑点，保存时不带回受限出处', async () => {
  const current: Item = {
    ...original,
    gaps: [{ gapId: '5', contentPath: 'purpose', question: '采用何种分组', state: 'OPEN' }],
    impacts: [
      {
        impactId: '10',
        target: original.target,
        targetName: '商品',
        kind: 'RECHECK',
        state: 'PENDING',
        origin: { noteId: '6', beforeRevision: 2, afterRevision: 3 },
      },
      {
        impactId: '12',
        target: original.target,
        targetName: '商品',
        kind: 'RECHECK',
        state: 'PENDING',
        origin: { changeId: '8' },
      },
    ],
    currentRevision: {
      ...original.currentRevision!,
      evidenceRefs: [
        {
          kind: 'NOTE',
          contentPath: 'purpose',
          noteId: '6',
          revisionId: '56',
          revision: 2,
          attachmentId: null,
          location: { section: 'BODY' },
          redacted: false,
          manualBasis: null,
        },
        {
          kind: 'NOTE',
          contentPath: 'purpose',
          noteId: null,
          revisionId: null,
          revision: null,
          attachmentId: null,
          location: null,
          redacted: true,
          manualBasis: null,
        },
      ],
    },
  };
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.includes('/changes/8'))
      return {
        target: '编号',
        factState: 'CONFIRMED',
        before: 0,
        after: null,
        latestReview: { evidenceText: '核对结构证据' },
      };
    if (url.includes('/business-notes/6?')) {
      const revision = Number(url.at(-1));
      return {
        content: { title: '来源资料', revision, body: '修订内容' + revision, attachments: [] },
      };
    }
    if (url.endsWith('/coverage')) return { missing: [], notApplicable: [], revisionId: '5' };
    return current;
  });
  vi.mocked(mutation)
    .mockReset()
    .mockRejectedValueOnce(
      new ApiError(400001, '请核对字段', [
        { field: 'draft.content.purpose', message: '请补全本项' },
      ]),
    )
    .mockResolvedValue({});
  renderEditor(current);
  expect(screen.getByText('部分来源需相应查看权限')).toBeInTheDocument();
  for (const [label, evidence] of [
    ['变化前资料', '修订内容2'],
    ['变化后资料', '修订内容3'],
    ['查看变化证据', '核对结构证据'],
    ['业务说明 · 第 2 版 · 正文', '修订内容2'],
  ]) {
    fireEvent.click(screen.getByRole('button', { name: label }));
    const dialog = within(await screen.findByRole('dialog'));
    await dialog.findByText(evidence);
    fireEvent.click(dialog.getAllByRole('button', { name: '关闭' }).at(-1)!);
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  }
  fireEvent.click(screen.getByText('移除引用'));
  fireEvent.change(screen.getByLabelText('核对结论 业务用途'), { target: { value: '按唯一编号' } });
  fireEvent.click(screen.getByText('保存草稿'));
  await screen.findByText('请补全本项');
  await waitFor(() => expect(screen.getByLabelText('业务用途')).toHaveFocus());
  fireEvent.change(screen.getByLabelText('业务用途'), { target: { value: '按唯一编号核算' } });
  fireEvent.click(screen.getByText('保存草稿'));
  await waitFor(() => expect(mutation).toHaveBeenCalledTimes(2));
  expect(vi.mocked(mutation).mock.calls[1][2]).toMatchObject({
    draft: {
      manualEvidence: [],
      gapResolutions: [{ gapId: '5', resolution: '按唯一编号' }],
      content: { purpose: '按唯一编号核算' },
    },
  });
});
it('提交期间阻止刷新和离开，未知失败后保留草稿', async () => {
  let fail!: (err: Error) => void;
  vi.mocked(mutation)
    .mockReset()
    .mockImplementation(
      () =>
        new Promise((_, reject) => {
          fail = reject;
        }),
    );
  vi.mocked(api).mockResolvedValue({ missing: [], notApplicable: [], revisionId: '5' });
  const router = renderEditor(original);
  fireEvent.change(screen.getByLabelText('业务用途'), { target: { value: '保留修订' } });
  const event = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(event);
  expect(event.defaultPrevented).toBe(true);
  fireEvent.click(screen.getByText('保存草稿'));
  await act(async () => {
    await router.navigate('/?next=2');
  });
  await screen.findByText('治理内容正在提交');
  expect(router.state.location.search).toBe('');
  await act(async () => fail(new Error('读回失败')));
  await screen.findByText('读回失败');
  expect(screen.getByLabelText('业务用途')).toHaveValue('保留修订');
});
it('已移除来源仅按原结构修订进行确认，不附带可编辑正文', async () => {
  vi.mocked(api).mockResolvedValue(original);
  vi.mocked(mutation).mockReset().mockResolvedValue({});
  renderEditor({
    ...original,
    actions: { ...original.actions, canEdit: false, canAcknowledgeRemoval: true },
  });
  fireEvent.click(screen.getByText('确认移除处理'));
  await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
  expect(vi.mocked(mutation).mock.calls[0][2]).toEqual({
    precondition: { expectedVersion: 1, expectedStructureRevisionId: '4' },
    action: 'ACK_REMOVAL',
    draft: undefined,
  });
});

/** 重复选择同版资料不增加依据，显式移除后另一次保存才清除。 */
it('重复选择正文只附一条来源，草稿回执精确到原修订和正文范围', async () => {
  vi.mocked(allowed).mockImplementation((_, code) => code === 'business-notes.view');
  const note = {
    id: '7',
    revisionId: '61',
    revision: 4,
    title: '设备范围',
    body: '核实设备编号',
    attachments: [],
  };
  vi.mocked(mutation).mockReset().mockResolvedValue({});
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/business-notes?')) return { items: [note] };
    if (url === '/business-notes/7') return { content: note };
    if (url.endsWith('/coverage')) return { revisionId: '5', notApplicable: [], missing: [] };
    return original;
  });
  try {
    renderEditor(original);
    for (let i = 0; i < 2; i++) {
      fireEvent.click(screen.getByRole('button', { name: '引用业务说明' }));
      fireEvent.mouseDown(await screen.findByRole('combobox', { name: '企业业务说明' }));
      fireEvent.click(
        await screen.findByText(note.title, { selector: '.ant-select-item-option-content' }),
      );
      fireEvent.click(await screen.findByRole('checkbox', { name: '正文' }));
      fireEvent.click(screen.getByRole('button', { name: '添加引用' }));
      await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    }
    expect(screen.getAllByRole('button', { name: '移除引用' })).toHaveLength(1);
    fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
    await waitFor(() => expect(mutation).toHaveBeenCalledOnce());
    expect(vi.mocked(mutation).mock.calls[0][2]).toMatchObject({
      draft: {
        manualEvidence: [
          {
            noteId: '7',
            revisionId: '61',
            location: { section: 'BODY', start: 0, end: note.body.length },
          },
        ],
      },
    });
  } finally {
    vi.mocked(allowed).mockReturnValue(false);
  }
});
