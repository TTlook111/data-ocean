import type {
  BarSeriesOption,
  LineSeriesOption,
  PieSeriesOption,
  ScatterSeriesOption,
} from 'echarts/charts';
import type { GridComponentOption, TooltipComponentOption } from 'echarts/components';
import type { ComposeOption, EChartsType } from 'echarts/core';
import { trendDrawDuration } from './overviewMotion';

/** 看板只注册现有的图形、坐标区和提示组件。 */
export type OverviewOptions = ComposeOption<
  | BarSeriesOption
  | LineSeriesOption
  | PieSeriesOption
  | ScatterSeriesOption
  | GridComponentOption
  | TooltipComponentOption
>;

/**
 * 用 ECharts 自身的图形动画保留坐标轴、缺口、堆叠及圆弧的统计含义。
 */
export function drawingOptions(
  options: OverviewOptions,
  delay: number,
  count: number,
  temporal: boolean,
) {
  const series = Array.isArray(options.series) ? options.series : [];
  const type = series[0]?.type;
  const duration = temporal ? trendDrawDuration : type === 'pie' ? 1150 : 1000;
  const stagger = type === 'bar' || type === 'scatter';
  const markDuration = stagger && count > 1 ? 300 : duration;
  const step = (duration - markDuration) / Math.max(1, count - 1);
  return {
    duration,
    options: {
      ...options,
      animation: true,
      animationDuration: 0,
      animationDurationUpdate: 0,
      series: series.map((item) => ({
        ...item,
        animationDuration: markDuration,
        animationDurationUpdate: 0,
        animationDelay: stagger ? (index: number) => delay + index * step : delay,
        animationEasing: 'linear' as const,
      })),
    },
  };
}

/**
 * 指示线只走当前时间轴，坐标来自已排版的 ECharts 图表。
 */
export function sweepAxis(
  instance: EChartsType,
  marker: HTMLDivElement | null,
  count: number,
  top: number,
  duration: number,
  delay: number,
) {
  if (!marker || count < 2) return;
  const left = instance.convertToPixel({ xAxisIndex: 0 }, 0);
  const right = instance.convertToPixel({ xAxisIndex: 0 }, count - 1);
  const bottom = instance.convertToPixel({ yAxisIndex: 0 }, 0);
  if (![left, right, bottom].every(Number.isFinite) || bottom <= top) return;
  marker.style.top = `${top}px`;
  marker.style.height = `${bottom - top}px`;
  return marker.animate(
    [
      { transform: `translateX(${left}px)`, opacity: 0.52 },
      { transform: `translateX(${right}px)`, opacity: 0.52 },
    ],
    { duration, delay, easing: 'linear' },
  );
}
