import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { Route, Routes, useLocation } from 'react-router';
import { beforeEach, expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { KnowledgeReleasePage } from '../../../src/modules/knowledge/KnowledgeReleasePage';
import { KnowledgeEffectiveVersionPage } from '../../../src/modules/knowledge/KnowledgeEffectiveVersionPage';

/**
 * 在同一份路由中验证发布准备、目标修订和生效版本回看。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

// 当前和上一版共享文档编号，冻结的修订及正文各自独立。
const when = '2026-06-03T06:00:00Z';
const version = {
  id: '14',
  documentId: '8',
  documentRevisionId: '21',
  revision: 2,
  taskId: '9',
  title: '站点',
  switchedAt: when,
  verifiedAt: when,
  availability: 'PAUSED',
  objects: ['采集表'],
  buildId: 'v2',
  embeddingRevisionId: '6',
};
const content = {
  title: '站点',
  purpose: '核对流量',
  exclusions: '不含试车',
  sections: [{ title: '读数', body: '按小时累计' }],
};
const run = {
  id: 'run',
  candidateId: '5',
  buildId: 'v2',
  state: 'RECOVERY_PASSED',
  createdAt: when,
};

/**
 * 只返回当前申请范围，遇到额外读请求时直接暴露测试错误。
 */
beforeEach(() => {
  vi.mocked(mutation).mockReset();
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.startsWith('/datasources/options'))
      return [{ id: '1', name: '测站库', lifecycle: 'ENABLED' }];
    if (url.includes('/document-options?'))
      return { items: [{ id: '8', title: '站点' }], pageNum: 1, pageSize: 20, total: 1 };
    if (url.includes('/releases?'))
      return {
        items: [
          {
            id: '9',
            documentId: '8',
            documentRevisionId: '21',
            title: '站点',
            status: 'PREPARED',
            version: 2,
            createdAt: when,
          },
        ],
        total: 1,
        pageNum: 1,
        pageSize: 10,
      };
    if (url.includes('/release-preflight?'))
      return {
        documentId: '8',
        documentTitle: '站点',
        documentRevisionId: '21',
        documentRevisionNumber: 2,
        baseRevisionNumber: 1,
        baseBindingId: '13',
        documentReady: true,
        reviewedTests: 0,
        embeddingRevisionId: null,
        issues: [
          '缺少已审核的关键能力数值题',
          '缺少已审核的使用边界说明题',
          '知识检索向量化节点未分配可用模型',
        ],
      };
    if (url.endsWith('/bindings/14'))
      return {
        current: version,
        previous: { ...version, id: '13', revision: 1, documentRevisionId: '20' },
        content,
        previousContent: { ...content, sections: [{ title: '小时用量', body: '原始计量说明' }] },
      };
    if (url.endsWith('/controls'))
      return {
        active: {
          id: '15',
          reason: '核对统计范围',
          pausedAt: when,
          runId: 'run',
          runBindingId: '14',
        },
        history: [],
        recovery: { state: 'RECOVERY_PASSED', runId: 'run', canRun: true, issue: null },
      };
    if (url.endsWith('/recovery/run'))
      return {
        taskId: '9',
        taskVersion: 2,
        pauseId: '15',
        current: true,
        validation: {
          run,
          history: [run],
          questions: [],
          canReadResults: true,
          canReadEvidence: true,
        },
      };
    if (url.includes('rollback')) return null;
    if (url.includes('/bindings?')) return { items: [version], pageNum: 1, pageSize: 10, total: 1 };
    throw new Error('未声明的数据请求 ' + url);
  });
});

/**
 * 用真实路由核实目标文档，避免仅验证按钮回调被调用。
 */
function Address() {
  const location = useLocation();
  return <output aria-label="目标地址">{location.pathname + location.search}</output>;
}

/**
 * 启用原有的发布和知识查看权限，不赋予直接切换权限。
 */
function open(url: string) {
  renderPage(
    <>
      <Address />
      <Routes>
        <Route path="/releases" element={<KnowledgeReleasePage />} />
        <Route path="/releases/versions/:id" element={<KnowledgeEffectiveVersionPage />} />
        <Route path="/releases/:id" element={<div>发布任务详情</div>} />
        <Route path="/knowledge/:id" element={<div>文档历史修订</div>} />
        {/* 发布准备可跳到指定模型节点，接收该跨模块导航。 */}
        <Route path="/models" element={<div>模型配置</div>} />
      </Routes>
    </>,
    url,
    ['knowledge.view', 'models.view', 'releases.view', 'releases.build', 'test-cases.view'],
  );
}

/**
 * 按用户提交的筛选进入确切历史文档，不把未应用的输入带入跳转。
 */
it('发布任务检索后打开原文档修订', async () => {
  open('/releases?source=1&pageNum=3&keyword=7');
  await screen.findByText('继续构建');
  const keyword = screen.getByLabelText('发布编号');
  fireEvent.change(keyword, { target: { value: '9' } });
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await waitFor(() => expect(screen.getByLabelText('目标地址')).toHaveTextContent('keyword=9'));
  expect(screen.getByLabelText('目标地址')).toHaveTextContent('pageNum=1');
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  // 重置会重建表单项，核实用户当前可见的输入框和地址。
  await waitFor(() => expect(screen.getByLabelText('发布编号')).toHaveValue(''));
  expect(screen.getByLabelText('目标地址')).not.toHaveTextContent('keyword=');
  fireEvent.click(await screen.findByRole('button', { name: '查看修订' }));
  await screen.findByText('文档历史修订');
  expect(screen.getByLabelText('目标地址')).toHaveTextContent(
    '/knowledge/8?source=1&revisionId=21',
  );
});

/**
 * 准备阶段可先固定已确认修订，缺少审核题和向量模型仍需在后续构建前解决。
 */
it('创建发布任务只保存实际确认修订，保留尚未满足的构建条件', async () => {
  vi.mocked(mutation).mockResolvedValue({ targetId: '29' });
  open('/releases?source=1&documentId=8&prepare=1');
  const scope = await screen.findByLabelText('发布准备核对');
  expect(scope).toHaveTextContent('缺少已审核的关键能力数值题');
  expect(scope).toHaveTextContent('缺少已审核的使用边界说明题');
  expect(within(scope).getByText('打开模型配置')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '创建任务' }));
  await screen.findByText('发布任务详情');
  expect(screen.getByLabelText('目标地址')).toHaveTextContent('/releases/29?');
  expect(mutation).toHaveBeenCalledWith(
    '/knowledge/sources/1/releases',
    'POST',
    { documentId: '8', documentRevisionId: '21' },
    'releases.build',
    expect.any(String),
  );
});

/**
 * 历史链接必须定位指定生效绑定，阅读上一版不能污染当前正文或来源。
 */
it('从兼容地址查看上版、关闭后阅读当前版', async () => {
  open('/releases?source=1&tab=active&bindingId=14');
  const previous = await screen.findByRole('button', { name: '查看上一版正文' });
  expect(screen.getByLabelText('目标地址')).toHaveTextContent('/releases/versions/14?');
  fireEvent.click(previous);
  const modal = within(await screen.findByRole('dialog'));
  expect(modal.getByText('原始计量说明')).toBeInTheDocument();
  expect(modal.queryByText('按小时累计')).toBeNull();
  fireEvent.click(modal.getByText('关闭'));
  await waitFor(() => expect(previous).toHaveFocus());
  fireEvent.click(screen.getByRole('button', { name: '阅读正式正文' }));
  const current = await screen.findByLabelText('正式知识正文');
  expect(current).toHaveTextContent('按小时累计');
  expect(current).not.toHaveTextContent('原始计量说明');
  expect(screen.getByLabelText('目标地址')).toHaveTextContent('read=body');
});

/**
 * 已通过的隔离验证只允许回看，没有恢复权限时页面不能自动解禁。
 */
it('从生效详情回看原恢复验证，返回时保持暂停', async () => {
  open('/releases/versions/14?source=1');
  fireEvent.click(await screen.findByRole('button', { name: '查看验证记录' }));
  await screen.findByText('隔离验证已通过，生产限制仍保持');
  expect(screen.queryByRole('button', { name: '确认恢复' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '返回版本详情' }));
  await screen.findByText('核对统计范围');
  expect(screen.getByLabelText('目标地址')).not.toHaveTextContent('recovery=');
  fireEvent.click(screen.getByRole('button', { name: '查看文档修订' }));
  await screen.findByText('文档历史修订');
  expect(screen.getByLabelText('目标地址')).toHaveTextContent('revisionId=21');
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 多个来源参数存在歧义时不可以任选一个来源查询正式版本。
 */
it('来源有歧义不读取绑定', async () => {
  open('/releases/versions/14?source=1&source=2');
  await screen.findByText('请从当前生效列表选择版本');
  expect(vi.mocked(api).mock.calls.some(([url]) => url.includes('/bindings/'))).toBe(false);
});

/** 当前生效和原任务列表各自持有查询，选择历史绑定时带回原搜索与页码。 */
it('生效版本列表恢复读取后可翻页查看，原任务的查询条件保持独立', async () => {
  const read = vi.mocked(api).getMockImplementation()!;
  const versions = vi
    .fn()
    .mockRejectedValueOnce(new Error('列表暂时不可用'))
    .mockResolvedValue({ items: [version], pageSize: 10, total: 14 });
  vi.mocked(api).mockImplementation((url, options) =>
    url.includes('/bindings?') ? versions(url) : read(url, options),
  );
  open('/releases?source=1&tab=active&keyword=9&versionKeyword=旧条件');
  fireEvent.click(await screen.findByRole('button', { name: '重新加载' }));
  await screen.findByText('采集表');
  expect(screen.getByText('r2')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  await waitFor(() => expect(screen.getByLabelText('文档名称')).toHaveValue(''));
  fireEvent.change(screen.getByLabelText('来源对象'), { target: { value: 'station' } });
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await waitFor(() => expect(versions.mock.calls.at(-1)![0]).toContain('object=station'));
  fireEvent.click(await screen.findByText('2'));
  await waitFor(() => expect(versions.mock.calls.at(-1)![0]).toContain('pageNum=2'));
  fireEvent.click(await screen.findByRole('button', { name: '查看版本' }));
  await screen.findByText('查看文档修订');
  expect(screen.getByLabelText('目标地址')).toHaveTextContent('versionPageNum=2');
  expect(screen.getByLabelText('目标地址')).toHaveTextContent('keyword=9');
  fireEvent.click(screen.getByText('查看文档修订'));
  await screen.findByText('文档历史修订');
  expect(screen.getByLabelText('目标地址')).toHaveTextContent('revisionId=21');
});

/** 预检失败只重读所选目标，切换发布页签后不污染原任务筛选。 */
it('选择发布文档后核对范围，重读失败不开放提交，可回到对应模型节点', async () => {
  const original = vi.mocked(api).getMockImplementation()!;
  let fail = true;
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url.includes('/release-preflight?') && fail) {
      fail = false;
      throw new Error('暂时不可读');
    }
    return original(url, options);
  });
  open('/releases?source=1');
  await screen.findByText('继续构建');
  fireEvent.click(screen.getByRole('tab', { name: '当前生效' }));
  await screen.findByText('查看版本');
  fireEvent.click(screen.getByRole('tab', { name: '发布任务' }));
  fireEvent.mouseDown(await screen.findByLabelText('发布文档'));
  fireEvent.click(await screen.findByText('站点', { selector: '.ant-select-item-option-content' }));
  await waitFor(() => expect(screen.getByLabelText('目标地址')).toHaveTextContent('documentId=8'));
  fireEvent.click(screen.getByRole('button', { name: '创建发布任务' }));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(await dialog.findByRole('button', { name: '重新加载' }));
  await dialog.findByLabelText('发布准备核对');
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByText('打开模型配置'));
  expect(await screen.findByText('模型配置')).toBeVisible();
  await waitFor(() =>
    expect(screen.getByLabelText('目标地址')).toHaveTextContent(
      '/models?tab=nodes&node=rag-embedding',
    ),
  );
});

it('发布任务列表读取失败后进入原任务，页码和发布编号不丢失', async () => {
  const original = vi.mocked(api).getMockImplementation()!;
  let failed = false;
  vi.mocked(api).mockImplementation(async (url, options) => {
    if (url.includes('/releases?') && !failed) {
      failed = true;
      throw new Error('列表中断');
    }
    return original(url, options);
  });
  open('/releases?source=1&keyword=9&pageNum=2');
  fireEvent.click(await screen.findByRole('button', { name: '重新加载' }));
  fireEvent.click(await screen.findByRole('button', { name: '站点' }));
  await screen.findByText('发布任务详情');
  expect(screen.getByLabelText('目标地址')).toHaveTextContent(
    '/releases/9?source=1&keyword=9&pageNum=2',
  );
});
