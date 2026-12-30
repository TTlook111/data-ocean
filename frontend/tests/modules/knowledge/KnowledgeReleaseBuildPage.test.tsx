import { fireEvent, screen } from '@testing-library/react';
import { Route, Routes } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { KnowledgeReleaseBuildPage } from '../../../src/modules/knowledge/KnowledgeReleaseBuildPage';

/**
 * 保留正式页面的路由、权限和命令处理，只提供任务回读结果。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

/**
 * 同一条中断记录对办理人和查看人应有不同的指引，取消后不能继续引导重试。
 */
it.each([
  ['BUILD_FAILED', true, '可点击「重新构建候选」'],
  ['BUILD_FAILED', false, '请联系有构建权限的人员'],
  ['CANCELED', true, '已取消'],
] as const)(
  '任务 %s、构建权限 %s 时保留追溯入口并按当前阶段提示',
  async (status, canBuild, hint) => {
    const id = '1222333444555666777';
    const candidateId = '1222333444555666888';
    const buildId = '6648853c-70c1-4368-a265-7de7cfdeaa18';
    const createdAt = '2026-12-16T09:00:00+08:00';
    /**
     * 已取消任务仍可回看之前的构建和空验证记录。
     */
    vi.mocked(api).mockImplementation(async (path) => {
      if (path.includes('/validations')) return { history: [] };
      return {
        // 显示业务来源。
        sourceName: '商品库',
        // 保留任务身份、当前状态和重试所需的输入。
        task: {
          id,
          candidateId,
          title: '门店销售',
          version: 1,
          fingerprint: 'test',
          status,
          createdAt,
        },
        // 任务已无其他准备阻断。
        issues: [],
        // 不含更早的候选。
        history: [],
        // 同一失败记录可能随任务取消转为历史事实。
        builds: [{ id: buildId, state: 'FAILED', failureCode: 'BUILD_INTERRUPTED', createdAt }],
      };
    });
    renderPage(
      <Routes>
        {/* 通过实际地址绑定任务编号和来源。 */}
        <Route path="/releases/:id" element={<KnowledgeReleaseBuildPage />} />
      </Routes>,
      '/releases/' + id + '?source=1',
      canBuild ? ['releases.view', 'releases.build'] : ['releases.view'],
    );
    await screen.findByRole('heading', { name: '门店销售' });
    expect(document.body).toHaveTextContent(hint);
    expect(document.body).not.toHaveTextContent('工作者');
    if (status === 'CANCELED' || !canBuild) {
      // 只读或已取消时不应出现可直接重试的操作。
      expect(screen.queryByText(/重新构建候选/)).toBeNull();
    } else {
      // 提示所指向的按钮可用。
      expect(screen.getByRole('button', { name: '重新构建候选' })).toBeEnabled();
    }
    // 未展开时不暴露长编号，按需查看时仍能准确关联对应记录。
    for (const key of [id, candidateId, buildId]) {
      expect(document.body).not.toHaveTextContent(key);
    }
    fireEvent.click(screen.getByText('技术详情'));
    for (const key of [id, candidateId, buildId]) {
      expect(document.body).toHaveTextContent(key);
    }
  },
);
