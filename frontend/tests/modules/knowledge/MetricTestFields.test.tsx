import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { Form, ConfigProvider, Button } from 'antd';
import { it, expect, vi } from 'vitest';
import { MetricTestFields } from '../../../src/modules/knowledge/MetricTestFields';

/** 切换日期窗口时按业务日期核对，数值零、明确空值和无记录不能合并。 */
function mount(disabled = false) {
  const finish = vi.fn();
  const options = [{ value: '7', label: '样本数' }];
  render(
    <ConfigProvider button={{ autoInsertSpace: false }} theme={{ token: { motion: false } }}>
      <Form
        onFinish={finish}
        initialValues={{
          metricRule: { metricId: '7', fromDate: '2026-03-01', toDate: '2026-03-03', filters: [] },
        }}
      >
        <MetricTestFields
          metrics={options}
          columns={[{ value: '3', label: '样本类型' }]}
          disabled={disabled}
        />
        <Button htmlType="submit">核对</Button>
      </Form>
    </ConfigProvider>,
  );
  return finish;
}
it('起止范围按日登记期望，筛选列移除后不提交孤立值', async () => {
  const finish = mount();
  const choose = async (label: string, text: string) => {
    fireEvent.mouseDown(screen.getByLabelText(label));
    // 上一个日期的选项仍可能挂载，只选择当前展开的日期菜单。
    fireEvent.click(
      await screen.findByText(text, {
        selector:
          '.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option-content',
      }),
    );
  };
  fireEvent.change(screen.getByLabelText('2026-03-01期望值'), { target: { value: '0' } });
  await choose('2026-03-02结果类型', '空值');
  await choose('2026-03-03结果类型', '无记录');
  expect(screen.queryByLabelText('2026-03-03期望值')).toBeNull();
  fireEvent.click(screen.getByText('添加筛选条件'));
  await choose('筛选字段', '样本类型');
  fireEvent.change(screen.getByLabelText('等于'), { target: { value: '复检' } });
  fireEvent.click(screen.getByText('移除'));
  fireEvent.click(screen.getByText('核对'));
  await waitFor(() => expect(finish).toHaveBeenCalledOnce());
  expect(finish.mock.calls[0][0]).toMatchObject({
    metricRule: { filters: [], metricId: '7' },
    expectedMetric: {
      points: [
        { date: '2026-03-01', state: 'VALUE', value: '0' },
        { date: '2026-03-02', state: 'NULL', value: null },
        { date: '2026-03-03', state: 'MISSING', value: null },
      ],
    },
  });
});
it('历史题目可核对日期和逐日期望，不能变更筛选', () => {
  mount(true);
  expect(screen.getByLabelText('开始日期')).toHaveValue('2026-03-01');
  expect(screen.getByLabelText('结束日期')).toBeDisabled();
  expect(screen.getByLabelText('2026-03-02结果类型')).toBeDisabled();
  expect(screen.queryByText('添加筛选条件')).toBeNull();
});
