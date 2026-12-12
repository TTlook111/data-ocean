import type { QueryResult } from './types';

/**
 * 只将服务端交付的一维分组结果转换为柱图，明细和日期序列不推测列义。
 */
export function barsFromResult(result: QueryResult) {
  if (
    result.series ||
    result.columns.length !== 2 ||
    result.columns[0].name !== 'dimension' ||
    result.columns[1].name !== 'value' ||
    !result.rows.length
  )
    return null;
  const values = result.rows.map(([, value]) => (value === null ? null : Number(value)));
  if (
    values.every((value) => value === null) ||
    result.rows.some((row) => row.length !== 2 || row[1]?.trim() === '') ||
    values.some((value) => value !== null && !Number.isFinite(value))
  )
    return null;

  // 先归一化再计算零轴，正负值跨越极大范围时也不溢出。
  const scale = Math.max(...values.map((value) => Math.abs(value ?? 0))) || 1;
  const normalized = values.map((value) => (value ?? 0) / scale);
  const low = Math.min(0, ...normalized);
  const span = Math.max(0, ...normalized) - low || 1;
  const zero = -low / span;
  const unit = result.unit ? '（' + result.unit + '）' : '';
  return {
    // 表头沿用查询交付的标签和单位。
    title: result.columns[0].label + ' · ' + result.columns[1].label + unit,
    // 不把已截断的分组展示为完整总体。
    truncated: result.truncated,
    // 零轴与条形长度共用比例，视图和导出不再排序或取前几名。
    zero,
    rows: result.rows.map(([label, value], i) => ({
      // 文本保留原有小数位，空值不换算成零。
      label: label ?? '空值',
      value,
      start: zero + Math.min(0, normalized[i]) / span,
      width: Math.abs(normalized[i]) / span,
      negative: normalized[i] < 0,
    })),
  };
}

/**
 * 展示与导出共用的分组图数据。
 */
export type BarChart = NonNullable<ReturnType<typeof barsFromResult>>;

/**
 * 在独立画布上导出全部可见分组，大结果沿用源顺序分栏，避免超过画布高度限制。
 */
export function drawBars(canvas: HTMLCanvasElement, chart: BarChart) {
  const columns = Math.ceil(chart.rows.length / 1000);
  const count = Math.ceil(chart.rows.length / columns);
  const width = 900;
  const step = 30;
  canvas.width = width * columns;
  canvas.height = count * step + 64;
  const ctx = canvas.getContext('2d');
  if (!ctx) throw new Error('无法生成图表图片。');
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.font = 'bold 16px sans-serif';
  ctx.fillStyle = '#182a44';
  ctx.fillText(chart.title + (chart.truncated ? ' · 结果已截断' : ''), 20, 30, width - 40);
  ctx.font = '14px sans-serif';
  chart.rows.forEach((row, index) => {
    // 每栏从上到下读取，原始数值始终独立排在右侧。
    const x = Math.floor(index / count) * width;
    const y = 60 + (index % count) * step;
    const left = x + 228;
    const plot = 470;
    ctx.fillStyle = '#e5eaf1';
    ctx.fillRect(left + chart.zero * plot, y - 15, 1, step);
    if (row.width > 0) {
      // 负数向零轴左侧延伸。
      ctx.fillStyle = row.negative ? '#bc5e29' : '#3166d6';
      ctx.fillRect(left + row.start * plot, y - 8, plot * row.width, 16);
    }
    ctx.textAlign = 'left';
    ctx.fillStyle = '#263951';
    ctx.fillText(row.label, x + 20, y + 5, 194);
    ctx.textAlign = 'right';
    ctx.fillText(row.value ?? '空值', x + width - 20, y + 5, 168);
  });
}
