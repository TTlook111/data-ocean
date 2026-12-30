import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api, ApiError } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { ModelCallsPage } from '../../../src/modules/models/ModelCallsPage';

// 保留真实路由、表单和分页，只模拟诊断记录的网络读取。
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

/**
 * 按实际请求参数返回独立页，确保筛选已传给服务端。
 */
function openCalls(search = '') {
  const queries: URLSearchParams[] = [];
  vi.mocked(api).mockImplementation(async (path) => {
    const params = new URL(path, 'http://diagnostics.test').searchParams;
    queries.push(params);
    const pageNum = Number(params.get('pageNum'));
    const metric = params.get('metric');
    const empty = params.get('keyword') === '无匹配';
    return {
      items: empty
        ? []
        : [
            {
              // 使用历史节点编码与不能确定执行结果的回执。
              id: 'provider:' + pageNum,
              configName: '历史模型' + pageNum,
              modelName: metric === 'uncertain' ? null : 'demo_v1',
              nodeCode: 'TABLE_EXPLANATION',
              state: metric === 'succeeded' ? 'SUCCEEDED' : 'FAILED',
              failureCode:
                metric === 'succeeded'
                  ? null
                  : metric === 'failed'
                    ? 'MODEL_TIMEOUT'
                    : 'MODEL_RESULT_UNKNOWN',
              protocol: 'OPENAI_CHAT_COMPLETIONS',
              revision: 2,
              recordedAt: '2025-12-12T02:00:00Z',
            },
          ],
      total: empty ? 0 : 34,
      pageNum,
      pageSize: Number(params.get('pageSize')),
    };
  });
  renderPage(<ModelCallsPage />, '/diagnostics' + search, ['diagnostics.view']);
  return queries;
}

/**
 * 按可见选项操作选择器，避免读取组件内部的隐藏副本。
 */
async function choose(name: string, label: string) {
  fireEvent.mouseDown(screen.getByRole('combobox', { name }));
  fireEvent.click(await screen.findByText(label, { selector: '.ant-select-item-option-content' }));
}

/**
 * 只授权诊断读取也能查看原因，禁用页签始终有可见解释。
 */
it('组合条件查询所有待核查记录，翻页和详情回看不丢条件', async () => {
  const queries = openCalls('?pageNum=2&pageSize=20');
  await screen.findByText('历史模型2');
  expect(screen.getByRole('tab', { name: /连接测试.*模型详情/ })).toHaveAttribute(
    'aria-disabled',
    'true',
  );
  expect(screen.getByRole('tab', { name: /配置变更.*暂未接入/ })).toHaveAttribute(
    'aria-disabled',
    'true',
  );
  const keyword = screen.getByLabelText('配置名称或实际模型');
  fireEvent.change(keyword, { target: { value: '  历史模型  ' } });
  await choose('调用节点', '表说明生成');
  await choose('调用状态', '待核查');
  expect(queries).toHaveLength(1);
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await screen.findByText('历史模型1');
  expect(Object.fromEntries(queries.at(-1)!)).toEqual({
    pageNum: '1',
    pageSize: '20',
    keyword: '历史模型',
    nodeCode: 'table-description',
    metric: 'uncertain',
  });
  // 尚未提交的输入不能覆盖分页使用的已应用条件。
  fireEvent.change(keyword, { target: { value: '未提交' } });
  fireEvent.click(screen.getByTitle('2'));
  await screen.findByText('历史模型2');
  expect(queries.at(-1)?.get('keyword')).toBe('历史模型');
  fireEvent.click(screen.getByRole('button', { name: '查看详情' }));
  const dialog = within(await screen.findByRole('dialog'));
  await waitFor(() =>
    expect(dialog.getByText(/节点和当次配置修订.*请求日志与用量记录/)).toBeVisible(),
  );
  expect(dialog.queryByText(/请先查看调用记录/)).toBeNull();
  fireEvent.click(dialog.getByRole('button', { name: '关闭' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(keyword).toHaveValue('未提交');
  expect(queries.at(-1)?.get('pageNum')).toBe('2');
  fireEvent.click(screen.getByRole('button', { name: '重置' }));
  await waitFor(() =>
    expect(Object.fromEntries(queries.at(-1)!)).toEqual({ pageNum: '1', pageSize: '20' }),
  );
});

/**
 * 复用原统计时刻核对状态，改查其他日期后不再沿用旧快照。
 */
it('下钻筛选保留截止时刻，拒绝倒置区间并支持返回原概览', async () => {
  const queries = openCalls(
    '?fromDate=2025-12-12&toDate=2025-12-12&metric=failed&asOf=2025-12-12T03:00:00Z&overviewPeriod=7&overviewFromDate=2025-12-06&overviewToDate=2025-12-12',
  );
  await screen.findByText('历史模型1');
  await choose('调用状态', '成功');
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await screen.findByText('成功', { selector: '.ant-tag' });
  expect(queries.at(-1)?.get('asOf')).toBe('2025-12-12T03:00:00Z');
  const count = queries.length;
  const start = screen.getByLabelText('发生日期（开始）');
  const end = screen.getByLabelText('发生日期（结束）');
  act(() => start.focus());
  fireEvent.click(start);
  fireEvent.change(start, { target: { value: '2025-12-14' } });
  act(() => end.focus());
  fireEvent.change(end, { target: { value: '2025-12-01' } });
  act(() => end.blur());
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  expect(await screen.findByText('开始日期不能晚于结束日期')).toBeVisible();
  expect(queries).toHaveLength(count);
  act(() => end.focus());
  fireEvent.click(end);
  fireEvent.change(end, { target: { value: '2025-12-15' } });
  act(() => end.blur());
  await waitFor(() => expect(screen.queryByText('开始日期不能晚于结束日期')).toBeNull());
  fireEvent.click(screen.getByRole('button', { name: '查询' }));
  await waitFor(() => expect(queries.at(-1)?.get('toDate')).toBe('2025-12-15'));
  expect(queries.at(-1)?.get('fromDate')).toBe('2025-12-14');
  expect(queries.at(-1)?.has('asOf')).toBe(false);
  expect(screen.getByRole('link', { name: '返回模型运行概览' })).toHaveAttribute(
    'href',
    '/model-overview?period=7&fromDate=2025-12-06&toDate=2025-12-12',
  );
});

/**
 * 筛选无结果与诊断权限不足必须分别表达。
 */
it('无匹配可清空，权限拒绝不继续显示记录', async () => {
  openCalls('?keyword=无匹配');
  await screen.findByText('没有匹配的记录');
  vi.mocked(api).mockRejectedValue(new ApiError(403003, '无权查看'));
  fireEvent.click(screen.getByRole('button', { name: '清空条件' }));
  expect(await screen.findByText('当前无权查看这些记录')).toBeVisible();
  expect(screen.queryByRole('table')).toBeNull();
});
