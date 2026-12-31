import { Button, DatePicker, Form, Input, Select, Table } from 'antd';
import dayjs, { type Dayjs } from 'dayjs';
import { metricDays, pointsByDay, type MetricPoint, type MetricRule } from './metricTest';

/**
 * 可选的同版治理身份。
 */
type Option = {
  /** 表单保存的依据标识。 */
  value: string;
  /** 选择器显示的指标或字段名称。 */
  label: string;
};

/**
 * 按日期绑定输入，缩短窗口或更换起日不会把旧数值挪给另一日。
 */
function ExpectedPoints({
  days,
  value = [],
  onChange,
  disabled,
}: {
  /** 需要逐日填写期望的业务日期。 */
  days: string[];
  /** 当前已录入的逐日期望值。 */
  value?: MetricPoint[];
  /** 回传编辑后的独立期望。 */
  onChange?: (value: MetricPoint[]) => void;
  /** 回看时是否锁定输入。 */
  disabled: boolean;
}) {
  const byDay = pointsByDay(days, value);
  /**
   * 仅用户明确填过的日期进入草稿。
   */
  function change(point: MetricPoint) {
    byDay.set(point.date, point);
    onChange?.(days.flatMap((day) => byDay.get(day) ?? []));
  }
  if (!days.length) return <span className="muted">请选择 1 至 366 天的业务日期</span>;
  return (
    <Table<string>
      rowKey={(day) => day}
      size="small"
      dataSource={days}
      pagination={days.length > 7 ? { pageSize: 7, showSizeChanger: false } : false}
      columns={[
        { title: '业务日期', render: (_, day) => day },
        {
          title: '预期结果',
          render: (_, day) => {
            // 默认等待输入数值，空值和缺行必须由审核人主动确认。
            const point = byDay.get(day);
            return (
              <div className="knowledge-metric-point">
                <Select
                  aria-label={day + '结果类型'}
                  size="small"
                  disabled={disabled}
                  value={point?.state ?? 'VALUE'}
                  options={[
                    { value: 'VALUE', label: '数值' },
                    { value: 'NULL', label: '空值' },
                    ...(days.length > 1 ? [{ value: 'MISSING', label: '无记录' }] : []),
                  ]}
                  onChange={(state) =>
                    change({ date: day, state, value: state === 'VALUE' ? '' : null })
                  }
                />
                {(!point || point.state === 'VALUE') && (
                  <Input
                    aria-label={day + '期望值'}
                    size="small"
                    inputMode="decimal"
                    maxLength={200}
                    disabled={disabled}
                    value={point?.value ?? ''}
                    onChange={(event) =>
                      change({ date: day, state: 'VALUE', value: event.target.value })
                    }
                  />
                )}
              </div>
            );
          },
        },
      ]}
    />
  );
}

/**
 * 固定指标、日期及独立期望，复用题单表单的保存、修订和审核。
 */
export function MetricTestFields({
  metrics,
  columns,
  disabled,
}: {
  /** 本文档引用的可用指标。 */
  metrics: Option[];
  /** 允许选作统计条件的字段。 */
  columns: Option[];
  /** 当前题目是否只供回看。 */
  disabled: boolean;
}) {
  const form = Form.useFormInstance();
  const rule: MetricRule | undefined =
    Form.useWatch('metricRule', { form, preserve: true }) ?? form.getFieldValue('metricRule');
  const days = metricDays(rule);
  return (
    <>
      {/* 只提供这份确认文档中的治理对象，运算及单位由后端从指标修订取得。 */}
      <Form.Item name={['metricRule', 'metricId']} label="业务指标">
        <Select disabled={disabled} options={metrics} />
      </Form.Item>
      <div className="knowledge-test-options knowledge-metric-dates">
        {(
          [
            ['fromDate', '开始日期'],
            ['toDate', '结束日期'],
          ] as const
        ).map(([key, label]) => (
          <Form.Item
            key={key}
            name={['metricRule', key]}
            label={label}
            getValueProps={(value?: string) => ({ value: value ? dayjs(value) : null })}
            normalize={(value: Dayjs | null) => value?.format('YYYY-MM-DD')}
          >
            <DatePicker
              disabled={disabled}
              format="YYYY-MM-DD"
              onKeyDown={(event) => {
                // 日期组件已处理回车选日，阻止浏览器同时提交尚未填完的标准题。
                if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
                  event.preventDefault();
                }
              }}
            />
          </Form.Item>
        ))}
      </div>
      {/* 额外条件只提交已确认字段和绑定值，指标自身的固定条件由编译器补齐。 */}
      <Form.List name={['metricRule', 'filters']}>
        {(fields, { add, remove }) => (
          <>
            {fields.map((field) => (
              <div key={field.key} className="knowledge-metric-filter">
                <Form.Item name={[field.name, 'fieldId']} label="筛选字段">
                  <Select disabled={disabled} options={columns} />
                </Form.Item>
                <Form.Item name={[field.name, 'value']} label="等于">
                  <Input disabled={disabled} maxLength={120} />
                </Form.Item>
                {!disabled && (
                  <Button type="text" onClick={() => remove(field.name)}>
                    移除
                  </Button>
                )}
              </div>
            ))}
            {!disabled && fields.length < 8 && (
              <Button className="knowledge-metric-add" size="small" onClick={() => add({})}>
                添加筛选条件
              </Button>
            )}
          </>
        )}
      </Form.List>
      {/* 预期单位和数值从独立依据填写，不从候选实测回填。 */}
      <Form.Item name={['expectedMetric', 'unit']} label="期望单位">
        <Input disabled={disabled} maxLength={80} placeholder="无单位可留空" />
      </Form.Item>
      <Form.Item name={['expectedMetric', 'points']} label="逐日期望">
        <ExpectedPoints days={days} disabled={disabled} />
      </Form.Item>
    </>
  );
}
