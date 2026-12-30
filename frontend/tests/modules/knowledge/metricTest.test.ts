import { expect, it } from 'vitest';
import {
  metricDays,
  metricExpected,
  metricNeeds,
  metricSummary,
  type MetricValues,
} from '../../../src/modules/knowledge/metricTest';

/**
 * 缩短或平移窗口只保留同日预期，零、空、缺行及小数原文分别保存。
 */
it('业务日期变化不移动原有预期或伪造缺测', () => {
  const rule = { metricId: '7', fromDate: '2026-11-19', toDate: '2026-11-21' };
  const values: MetricValues = {
    unit: 'kWh',
    points: [
      { date: '2026-11-19', state: 'VALUE', value: '0.000' },
      { date: '2026-11-20', state: 'VALUE', value: '9.250' },
      { date: '2026-11-21', state: 'MISSING', value: null },
    ],
  };
  expect(metricNeeds(rule, values)).toEqual([]);
  const shifted = { ...rule, fromDate: '2026-11-20', toDate: '2026-11-22' };
  expect(metricDays(shifted)).toEqual(['2026-11-20', '2026-11-21', '2026-11-22']);
  expect(metricExpected(shifted, values).points).toEqual(values.points.slice(1));
  expect(metricNeeds(shifted, values)).toContain('逐日期望');
  expect(metricSummary(metricExpected({ ...rule, toDate: rule.fromDate }, values))).toBe(
    '0.000 · kWh',
  );
});

/**
 * 单值聚合空行需记为 SQL 空值，过长窗口和空输入无法审核。
 */
it('审核区分单日空值与尚未输入', () => {
  const rule = { metricId: '7', fromDate: '2026-11-20', toDate: '2026-11-20' };
  const point = { date: '2026-11-20', state: 'MISSING', value: null } as const;
  expect(metricExpected(rule, { unit: '箱', points: [point] }).points).toEqual([]);
  expect(metricNeeds(rule, { unit: '箱', points: [point] })).toContain('逐日期望');
  expect(metricNeeds(rule, { unit: '箱', points: [{ ...point, state: 'NULL' }] })).toEqual([]);
  expect(
    metricNeeds(rule, { unit: '箱', points: [{ ...point, state: 'VALUE', value: '' }] }),
  ).toContain('逐日期望');
  expect(metricDays({ ...rule, toDate: '2028-11-20' })).toEqual([]);
});
