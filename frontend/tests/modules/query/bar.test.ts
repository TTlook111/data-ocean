import { expect, it } from 'vitest';
import { barsFromResult } from '../../../src/modules/query/bar';
import type { QueryResult } from '../../../src/modules/query/types';

// 同一份按业务要求排序的 Top 5，不在前端重新排名。
const ranking: QueryResult = {
  columns: [
    { name: 'dimension', label: '站点' },
    { name: 'value', label: '净流量' },
  ],
  rows: [
    ['东', '-20'],
    ['北', '5'],
    ['南', '0'],
    ['西', null],
    ['中', '80'],
  ],
  truncated: false,
  scope: '前五个站点',
  unit: '吨',
  dataUpdatedAt: null,
};

/**
 * 负值从零轴向左延伸，零、空值及原始顺序均保留。
 */
it('五个站点共享零刻度并保留原始单位和名次', () => {
  const chart = barsFromResult(ranking)!;
  expect(chart.title).toBe('站点 · 净流量（吨）');
  expect(chart.zero).toBeCloseTo(0.2);
  expect(chart.rows[0]).toMatchObject({ start: 0, width: 0.2, negative: true });
  expect(chart.rows.map((row) => [row.label, row.value])).toEqual(ranking.rows);
  expect(chart.rows.at(-1)?.width).toBeCloseTo(0.8);
});

/**
 * 避免把普通明细、无数值结果及不合法的数字交给图表。
 */
it('无可比较的分组时只展示原表格', () => {
  expect(
    barsFromResult({
      ...ranking,
      columns: [{ name: 'id', label: '站点编号' }, ranking.columns[1]],
    }),
  ).toBeNull();
  for (const value of [null, '', '异常', 'Infinity']) {
    // 无法形成有意义的数值比例。
    expect(barsFromResult({ ...ranking, rows: [['东', value]] })).toBeNull();
  }
});
