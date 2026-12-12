import dayjs from 'dayjs';

/**
 * 审核人固定的指标范围，不含 SQL 或独立期望。
 */
export type MetricRule = {
  /**
   * 当前文档引用的指标编号。
   */
  metricId?: string;
  /**
   * 固定窗口首日。
   */
  fromDate?: string;
  /**
   * 固定窗口末日，包含当天。
   */
  toDate?: string;
  /**
   * 字段稳定身份和源端等值条件。
   */
  filters?: {
    /** 固定统计条件对应的字段。 */
    fieldId?: string;
    /** 该字段应匹配的业务取值。 */
    value?: string;
  }[];
};

/**
 * 按业务日期保存结果，数值用原始十进制文本传递。
 */
export type MetricPoint = {
  /**
   * 实际或预期的业务日期。
   */
  date: string;
  /**
   * 独立区分数值、SQL 空值和分组无行。
   */
  state: 'VALUE' | 'NULL' | 'MISSING';
  /**
   * 保留数值原文及其精度。
   */
  value: string | null;
};

/**
 * 同一单位下的独立预期或实际观测。
 */
export type MetricValues = {
  /**
   * 整个窗口的单位。
   */
  unit: string;
  /**
   * 按业务日期排列。
   */
  points: MetricPoint[];
};

/**
 * 展开固定业务日范围，最多沿用正式问数的 366 个日期。
 */
export function metricDays(rule?: MetricRule) {
  if (!rule?.fromDate || !rule.toDate) return [];
  const start = dayjs(rule.fromDate);
  const days = dayjs(rule.toDate).diff(start, 'day') + 1;
  if (!Number.isInteger(days) || days < 1 || days > 366) return [];
  return Array.from({ length: days }, (_, i) => start.add(i, 'day').format('YYYY-MM-DD'));
}

/**
 * 单日聚合一定返回一行，缩为单日时请审核人重新确定原来标作缺行的期望。
 */
export function pointsByDay(days: string[], values?: MetricPoint[] | null) {
  return new Map(
    (values ?? [])
      .filter((point) => days.length !== 1 || point.state !== 'MISSING')
      .map((point) => [point.date, point]),
  );
}

/**
 * 更换日期后只保存仍属于新范围且由审核人实际填写的期望。
 */
export function metricExpected(rule?: MetricRule, value?: Partial<MetricValues>): MetricValues {
  const days = metricDays(rule);
  const points = pointsByDay(days, value?.points);
  return {
    unit: value?.unit ?? '',
    points: days.flatMap((day) => points.get(day) ?? []),
  };
}

/**
 * 在审核入口说明确切缺项，最终判定继续由服务端执行。
 */
export function metricNeeds(rule?: MetricRule, expected?: MetricValues) {
  const missing: string[] = [];
  const days = metricDays(rule);
  if (!rule?.metricId) missing.push('业务指标');
  if (!days.length) missing.push('有效业务日期');
  if (rule?.filters?.some((item) => !item?.fieldId || !item.value?.trim()))
    missing.push('筛选条件');
  const points = metricExpected(rule, expected).points;
  if (
    !points.length ||
    points.length !== days.length ||
    points.some((p) =>
      p.state === 'VALUE'
        ? !/^[+-]?(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)$/.test(p.value ?? '')
        : p.state !== 'NULL' && !(p.state === 'MISSING' && days.length > 1),
    )
  )
    missing.push('逐日期望');
  return missing;
}

/**
 * 无行与 SQL 空值分别回看，零值和小数保留原文。
 */
export function metricPointText(point: MetricPoint) {
  return point.state === 'MISSING'
    ? '无记录'
    : point.state === 'NULL'
      ? '空值'
      : (point.value ?? '—');
}

/**
 * 列表中显示单值或逐日数量，详情可逐日查看。
 */
export function metricSummary(data: MetricValues) {
  const value =
    data.points.length === 1 ? metricPointText(data.points[0]) : `${data.points.length} 天`;
  return data.unit ? `${value} · ${data.unit}` : value;
}
