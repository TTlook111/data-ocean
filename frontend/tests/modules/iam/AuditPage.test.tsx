import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { AuditPage } from '../../../src/modules/iam/AuditPage';

// 只替代网络请求，查询、分页与审计详情使用真实组件。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

/**
 * 使用同一批操作模拟列表和详情，保留查询参数供筛选契约核对。
 */
function openAudit(codes: string[], search = '') {
  const rows = codes.map((actionCode, index) => ({
    // 编号与操作者固定，确保核对的是操作类型。
    id: String(index + 1),
    actor: { kind: 'USER', displayName: '测试管理员', username: 'demo' },
    actionCode,
    targetType: 'test',
    targetName: '测试记录',
    outcome: 'SUCCESS',
    occurredAt: '2026-12-12T02:00:00Z',
  }));
  const queries: URLSearchParams[] = [];
  vi.mocked(api).mockImplementation(async (path) => {
    const url = new URL(path, 'http://audit.test');
    if (url.pathname === '/iam/audit-records') {
      // 按后端实际编码精确匹配，条件没有命中时返回空页。
      const params = url.searchParams;
      queries.push(params);
      const code = params.get('actionCode');
      const items = rows.filter((item) => !code || item.actionCode === code);
      return {
        items,
        pageNum: Number(params.get('pageNum') ?? 1),
        pageSize: 10,
        total: code ? items.length : 23,
      };
    }
    return rows.find((item) => url.pathname === '/iam/audit-records/' + item.id);
  });
  renderPage(<AuditPage />, '/iam/audit' + search, ['audit.view']);
  return queries;
}

/**
 * 治理、发布、反馈与管理失败审计均使用实际动作编码，不用功能权限名替代。
 */
it('常见业务操作显示具体中文名称', async () => {
  const cases = [
    ['governance.edit', '编辑治理条目'],
    ['governance.suggest', '生成治理建议'],
    ['versions.pause', '暂停知识版本'],
    ['versions.rollback', '回退知识版本'],
    ['releases.publish', '发布知识版本'],
    ['test-cases.judge', '人工判定标准题'],
    ['feedback.issue.merge', '合并反馈事项'],
    ['feedback.technical.followup', '更新技术处理进展'],
    ['feedback.source.followup', '更新源数据处理进展'],
    ['users.impact-preview', '核对人员操作影响'],
  ];
  openAudit(cases.map(([code]) => code));
  const list = within(screen.getByRole('region', { name: '权限审计' }));
  const rows = await list.findAllByText('测试记录');
  for (const [index, [, label]] of cases.entries()) {
    // 同行核对，避免不同编码错配中文名称。
    expect(rows[index].closest('tr')).toHaveTextContent(label);
  }
});

/**
 * 新编码无需等前端更新即可按原码辨认并筛选；已知动作可按名称或编码搜索。
 */
it.each([
  ['feedback.issue.merge', '合并反馈事项', '合并反馈'],
  ['knowledge.generate', '生成知识规划或草稿', '知识规划'],
  ['versions.pause', '暂停知识版本', 'versions.pause'],
  ['future.new-operation', 'future.new-operation', 'new-operation'],
])('审计列表、详情和筛选对 %s 使用同一名称', async (code, label, keyword) => {
  const queries = openAudit([code, code], '?actor=demo&pageNum=2&pageSize=10');
  const list = within(screen.getByRole('region', { name: '权限审计' }));
  const rows = await list.findAllByText('测试记录');
  expect(rows[0].closest('tr')).toHaveTextContent(label);
  fireEvent.click(within(rows[0].closest('tr')!).getByRole('button', { name: /查\s*看/ }));
  const drawer = within(await screen.findByRole('dialog'));
  expect(await drawer.findByText(label)).toBeVisible();
  fireEvent.click(drawer.getAllByRole('button', { name: /关\s*闭/ })[0]);
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());

  // 同一编码出现多次只生成一个筛选项，查询回到第一页且保留其他条件。
  const picker = screen.getByRole('combobox', { name: '操作类型' });
  fireEvent.mouseDown(picker);
  fireEvent.change(picker, { target: { value: keyword } });
  fireEvent.click(await screen.findByText(label, { selector: '.ant-select-item-option-content' }));
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await waitFor(() => expect(queries.at(-1)?.get('actionCode')).toBe(code));
  expect(queries.at(-1)?.get('pageNum')).toBe('1');
  expect(queries.at(-1)?.get('actor')).toBe('demo');
});

/** 检索未命中后从原分页恢复，清空后不带回已失效的动作编码。 */
it('重置审计筛选后可继续翻页，不恢复旧条件', async () => {
  const queries = openAudit(['users.edit'], '?actionCode=users.enable&pageNum=2&pageSize=10');
  await waitFor(() => expect(queries[0]?.get('actionCode')).toBe('users.enable'));
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  await screen.findByText('测试记录');
  expect(queries.at(-1)?.has('actionCode')).toBe(false);
  fireEvent.click(screen.getByText('3'));
  await waitFor(() => expect(queries.at(-1)?.get('pageNum')).toBe('3'));
  expect(queries.at(-1)?.get('pageSize')).toBe('10');
  expect(queries.at(-1)?.has('actionCode')).toBe(false);
});
