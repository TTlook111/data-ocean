import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { KnowledgeDraftGeneration } from '../../../src/modules/knowledge/KnowledgeDraftGeneration';
import { KnowledgeTestSuggestions } from '../../../src/modules/knowledge/KnowledgeTestSuggestions';

/**
 * 只替换网络请求，保留当前修订、建议选择和写入恢复的实际行为。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

// 同一规划有两个不同章节，主动依据按稳定序号选择。
const facts = [
  { number: 1, label: '站点' },
  { number: 2, label: '流量' },
];
const endpoint = '/knowledge/sources/1/plans/3/drafts';

/**
 * 其他测试不能继承上轮页面的接口状态。
 */
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});

/**
 * 同一组件分别验证新建和更新，入口沿用正式权限。
 */
function openGeneration(existingDocumentId: string | null, taskId?: string, mayEdit = true) {
  const started = vi.fn();
  renderPage(
    <KnowledgeDraftGeneration
      endpoint={endpoint}
      source="1"
      suggestionIndex={2}
      suggestion={{ title: '观测', purpose: '采集', basis: [2, 1, 2], existingDocumentId }}
      facts={facts}
      taskId={taskId}
      mayEdit={mayEdit}
      started={started}
    />,
    '/',
    ['knowledge.view', 'knowledge.generate', ...(mayEdit ? ['knowledge.edit'] : [])],
  );
  return started;
}

/**
 * 资料范围按勾选顺序归一。同一未知提交不能改变命令号或丢掉人工填写。
 */
it('生成正文在返回未知时按同一选择重试', async () => {
  vi.mocked(mutation)
    .mockRejectedValueOnce(new Error('回执丢失'))
    .mockResolvedValueOnce({ targetId: '4' });
  const started = openGeneration(null);
  fireEvent.click(screen.getByRole('button', { name: '核对生成范围' }));
  const purpose = await screen.findByLabelText('本次业务用途');
  fireEvent.change(purpose, { target: { value: '  核实流量  ' } });
  const submit = screen.getByRole('button', { name: '生成正文' });
  fireEvent.click(submit);
  await screen.findByText('回执丢失');
  expect(purpose).toHaveValue('  核实流量  ');
  fireEvent.click(submit);
  await waitFor(() => expect(started).toHaveBeenCalledWith('4'));
  const first = vi.mocked(mutation).mock.calls[0];
  expect(first.slice(0, 4)).toEqual([
    endpoint,
    'POST',
    { title: '观测', purpose: '核实流量', basis: [1, 2], suggestionIndex: 2 },
    'knowledge.generate',
  ]);
  expect(vi.mocked(mutation).mock.calls[1]).toEqual(first);
});

/**
 * 正式结果必须保留原稿，既有文档不默认替换任意章节，新文档整篇采纳。
 */
it.each([true, false])('正文采纳只写草稿，更新模式 %s', async (update) => {
  const existing = update ? '8' : null;
  const changes = facts.map(({ label, number }) => ({
    original: update ? { title: label, body: '原文' + number } : null,
    proposed: { title: label, body: '正文' + number },
    basis: [{ number, label }],
  }));
  vi.mocked(api).mockResolvedValue({ state: 'SUCCEEDED', existingDocumentId: existing, changes });
  vi.mocked(mutation).mockResolvedValue({ targetId: '8', version: 4 });
  openGeneration(existing, '4');
  const submit = await screen.findByRole('button', {
    name: update ? '保存所选更新为草稿' : '采纳并保存草稿',
  });
  if (update) {
    // 人工逐项选择，仅选中第二节。
    expect(submit).toBeDisabled();
    expect(screen.getByText('原文1')).toBeVisible();
    fireEvent.click(screen.getByRole('checkbox', { name: /采纳「流量」/ }));
  }
  fireEvent.click(submit);
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      endpoint + '/4/adoptions',
      'POST',
      { changes: update ? [1] : [0, 1] },
      'knowledge.edit',
      expect.any(String),
    ),
  );
  expect(mutation).toHaveBeenCalledOnce();
});

/**
 * 旧任务已被采纳时保留查看入口，不能再把它写入新文档。
 */
it('已采纳文档只留返回原稿的链接', async () => {
  vi.mocked(api).mockResolvedValue({
    state: 'SUCCEEDED',
    existingDocumentId: '8',
    appliedDocumentId: '8',
    changes: [],
  });
  openGeneration('8', '4');
  expect(await screen.findByRole('link', { name: '打开文档' })).toHaveAttribute(
    'href',
    '/knowledge/8?source=1',
  );
  expect(screen.queryByText('重新核对范围')).toBeNull();
  expect(screen.queryByText('保存所选更新为草稿')).toBeNull();
});

/**
 * 现有文档缺少编辑资格时不提供正文生成入口。
 */
it('只读账号不能发起已有文档的正文更新', () => {
  openGeneration('8', undefined, false);
  expect(screen.queryByRole('button', { name: '核对更新范围' })).toBeNull();
  expect(mutation).not.toHaveBeenCalled();
});

/**
 * 生成和采纳都以明确的文档修订和原候选序号办理，不在页面合成预期数值。
 */
it('题目建议保存成功后只能打开已保存草稿', async () => {
  let generated = false;
  let saved = false;
  const openTest = vi.fn();
  const path = '/knowledge/sources/1/test-cases/suggestions';
  vi.mocked(api).mockImplementation(async () =>
    generated
      ? {
          id: '7',
          state: 'SUCCEEDED',
          candidates: [
            {
              question: '站点如何编号',
              mode: 'EXPLANATION',
              coverage: 'BOUNDARY',
              validationHint: '按正式编号',
              sectionTitles: ['编号'],
              testId: saved ? '11' : null,
            },
          ],
        }
      : null,
  );
  vi.mocked(mutation).mockImplementation(async (url) => {
    // 用不同回执标识生成任务和已保存题目。
    if (url === path) generated = true;
    else saved = true;
    return { targetId: saved ? '11' : '7' };
  });
  renderPage(
    <KnowledgeTestSuggestions
      source="1"
      documents={[{ id: '8', title: '观测', revisionId: '9' }]}
      close={vi.fn()}
      openTest={openTest}
    />,
    '/',
    ['test-cases.edit', 'knowledge.view'],
  );
  const generate = screen.getByRole('button', { name: '生成建议' });
  await waitFor(() => expect(generate).toBeEnabled());
  fireEvent.click(generate);
  const adopt = await screen.findByRole('button', { name: '保存为草稿' });
  expect(mutation).toHaveBeenCalledWith(
    path,
    'POST',
    { documentId: '8', documentRevisionId: '9' },
    'test-cases.edit',
    expect.any(String),
  );
  expect(screen.getByText('依据章节 编号')).toBeInTheDocument();
  fireEvent.click(adopt);
  fireEvent.click(await screen.findByRole('button', { name: '查看草稿' }));
  expect(openTest).toHaveBeenCalledWith('11');
  expect(mutation).toHaveBeenLastCalledWith(
    path + '/7/adoptions',
    'POST',
    { index: 0 },
    'test-cases.edit',
    expect.any(String),
  );
  expect(screen.queryByText('保存为草稿')).toBeNull();
});
