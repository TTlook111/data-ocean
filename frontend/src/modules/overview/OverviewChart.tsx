import { BarChart, LineChart, PieChart, ScatterChart } from 'echarts/charts';
import type { BarSeriesOption, LineSeriesOption } from 'echarts/charts';
import { GridComponent, TooltipComponent } from 'echarts/components';
import { init, use as registerCharts } from 'echarts/core';
import type { EChartsType } from 'echarts/core';
import { SVGRenderer } from 'echarts/renderers';
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import type { KeyboardEvent, PointerEvent } from 'react';
import { drawingOptions, sweepAxis, type OverviewOptions } from './overviewDraw';
import type { OverviewMotion } from './overviewMotion';
import { periodLabel, valueText } from './types';
import type { DashboardPoint, DashboardRange, DashboardSeries } from './types';

// 懒加载页面只注册趋势和分类图需要的渲染组件。
registerCharts([
  BarChart,
  LineChart,
  PieChart,
  ScatterChart,
  GridComponent,
  TooltipComponent,
  SVGRenderer,
]);

/**
 * 通过起止日期联动，避免周、月桶或缺失区间按数组位置错配。
 */
function showDate(instance: EChartsType, points: DashboardRange[], range?: DashboardRange) {
  const index = range
    ? points.findIndex(
        (point) => point.fromDate === range.fromDate && point.toDate === range.toDate,
      )
    : -1;
  if (index >= 0) {
    // 复用 ECharts 原生提示框，同时保留各图自己单位和真实空缺。
    instance.dispatchAction({ type: 'showTip', seriesIndex: 0, dataIndex: index });
  } else {
    // 没有相同统计区间时，收起上一日提示。
    instance.dispatchAction({ type: 'hideTip' });
    instance.dispatchAction({ type: 'updateAxisPointer', currTrigger: 'leave' });
  }
}

/**
 * 在一个焦点内读取各图的数据点，完整数值另有可展开数据表。
 */
export function OverviewChart<M extends string>({
  title,
  motion,
  points,
  series,
  ring = false,
  dots = false,
  rank = false,
  stacked = false,
  ringSurface = '#ffffff',
  onDrill,
  onSettled,
}: {
  /** 图表的可访问名称。 */
  title: string;
  /** 当前看板的播放节奏和同日读数组。 */
  motion?: OverviewMotion;
  /** 趋势点或环图对应的全期统计。 */
  points: DashboardPoint<M>[];
  /** 保持顺序的指标图例。 */
  series: DashboardSeries<M>[];
  /** 结案分布使用环图。 */
  ring?: boolean;
  /** 可重叠维护状态使用分类点图。 */
  dots?: boolean;
  /** 按总用量排列的水平条形图。 */
  rank?: boolean;
  /** 输入及输出在同一时间柱内堆叠。 */
  stacked?: boolean;
  /** 环图分割线使用面板底色。 */
  ringSurface?: string;
  /** 从选中的指标和时间点打开原回执。 */
  onDrill?: (measure: M, point: DashboardPoint<M>) => void;
  /** 绘制结束后强调面板已有读数。 */
  onSettled?: () => void;
}) {
  const reader = useId();
  const host = useRef<HTMLDivElement>(null);
  const marker = useRef<HTMLDivElement>(null);
  const chart = useRef<EChartsType>(null);
  const stopDrawing = useRef<(() => void) | undefined>(undefined);
  const [active, setActive] = useState<string | null>(null);
  const distribution = ring || dots || rank;
  const readingsGroup = motion?.readings;
  const drillEnabled = Boolean(onDrill);
  const hasData = points.some((point) =>
    series.some(({ measure }) => {
      // 真实零值趋势可以绘制，全零环图沿用现有空环语义。
      const value = point[measure];
      return typeof value === 'number' && Number.isFinite(value) && (!ring || value > 0);
    }),
  );
  const width = distribution ? series.length : points.length;
  // 刷新、改期或排行变化后仍按原日期或指标读数，不能把旧序号套到新数据。
  const index =
    active === null
      ? -1
      : distribution
        ? series.findIndex((item) => item.measure === active)
        : points.findIndex((item) => periodLabel(item) === active);
  const position = index < 0 ? null : index;
  if (active !== null && position === null) {
    // 原读数已移出可见范围，后续恢复数据时须重新选择。
    setActive(null);
  }
  const options = useMemo<OverviewOptions>(() => {
    // 环形分布使用全期互斥分类，直接对应图例和统计明细。
    if (ring) {
      return {
        animation: false,
        tooltip: { trigger: 'item', confine: true, renderMode: 'richText' },
        series: [
          {
            type: 'pie',
            radius: ['66%', '86%'],
            label: { show: false },
            stillShowZeroSum: false,
            showEmptyCircle: true,
            emptyCircleStyle: { color: '#e7e2d8' },
            itemStyle: { borderWidth: 2, borderColor: ringSurface, borderRadius: 1 },
            data: series.map((item) => ({
              name: item.label,
              value: points[0]?.[item.measure] ?? 0,
              itemStyle: { color: item.color },
            })),
          },
        ],
      };
    }
    if (dots) {
      // 各分类使用同一数量轴，类别重叠时各自显示原值。
      return {
        animation: false,
        grid: { left: 8, right: 30, top: 18, bottom: 12, outerBoundsMode: 'same' },
        tooltip: { trigger: 'item', confine: true, renderMode: 'richText' },
        xAxis: {
          type: 'value',
          min: 0,
          minInterval: 1,
          splitNumber: 4,
          axisLabel: { color: '#526279' },
          splitLine: { lineStyle: { color: '#e8edf2' } },
        },
        yAxis: {
          type: 'category',
          inverse: true,
          data: series.map((item) => item.label),
          axisLine: { show: false },
          axisTick: { show: false },
          axisLabel: { color: '#526279' },
        },
        series: [
          {
            type: 'scatter',
            symbolSize: 10,
            encode: { x: 0, y: 1, tooltip: [0] },
            label: {
              show: true,
              position: 'right',
              formatter: ({ value }) => (Array.isArray(value) ? String(value[0]) : ''),
            },
            data: series.map((item, index) => ({
              name: item.label,
              value: [points[0]?.[item.measure] ?? '-', index],
              itemStyle: { color: item.color },
            })),
          },
        ],
      };
    }
    if (rank) {
      // 长模型名称在轴上限宽，提示和数据表保留全称与精确用量。
      return {
        animation: false,
        grid: { left: 4, right: 60, top: 8, bottom: 12, outerBoundsMode: 'same' },
        tooltip: {
          trigger: 'item',
          confine: true,
          renderMode: 'richText',
          valueFormatter: (value) => valueText(Number(value)) + ' Token',
        },
        xAxis: { type: 'value', show: false, min: 0 },
        yAxis: {
          type: 'category',
          inverse: true,
          data: series.map((item) => item.label),
          axisLine: { show: false },
          axisTick: { show: false },
          axisLabel: { color: '#526279', width: 142, overflow: 'truncate' },
        },
        series: [
          {
            type: 'bar',
            barMaxWidth: 22,
            itemStyle: { borderRadius: [0, 3, 3, 0] },
            label: {
              show: true,
              position: 'right',
              color: '#1f2937',
              formatter: ({ value }) => valueText(Number(value)),
            },
            data: series.map((item) => ({
              name: item.label,
              value: points[0]?.[item.measure] ?? 0,
              itemStyle: { color: item.color },
            })),
          },
        ],
      };
    }
    // 峰值采用已知用量之和，强调色沿用当次系列的主题色。
    const stacks = stacked
      ? points.map((point) => series.reduce((sum, item) => sum + (point[item.measure] ?? 0), 0))
      : [];
    const peak = stacks.reduce((largest, amount) => Math.max(largest, amount), 0);
    const peakIndex = peak > 0 ? stacks.indexOf(peak) : -1;
    const peakSeries = series.reduce((last, item, index) => {
      // 只在该柱最后一个可见分段上显示总峰值。
      return (points[peakIndex]?.[item.measure] ?? 0) > 0 ? index : last;
    }, -1);
    return {
      animation: false,
      grid: { left: 4, right: 16, top: stacked ? 28 : 14, bottom: 4, outerBoundsMode: 'same' },
      tooltip: {
        trigger: 'axis',
        confine: true,
        renderMode: 'richText',
        axisPointer: { type: 'line' },
      },
      xAxis: {
        type: 'category',
        boundaryGap: stacked,
        data: points.map((point) => point.toDate),
        axisLine: { show: false },
        axisTick: { show: false },
        axisLabel: {
          color: '#526279',
          hideOverlap: true,
          showMinLabel: true,
          showMaxLabel: true,
          formatter: (date: string, index: number) => {
            // 有调用但全段未知时标出原因，区别于没有调用的零值。
            const label = date.slice(5).replace('-', '/');
            return stacked && series.every((item) => points[index]?.[item.measure] === null)
              ? label + '\n用量未知'
              : label;
          },
        },
      },
      yAxis: {
        type: 'value',
        min: 0,
        minInterval: series.some((item) => item.decimals) ? undefined : 1,
        splitNumber: 4,
        axisLabel: {
          color: '#526279',
          formatter: stacked
            ? (value: number) => (value >= 1000 ? `${value / 1000}k` : String(value))
            : undefined,
        },
        splitLine: { lineStyle: { color: '#e8edf2' } },
      },
      series: series.map((item, index): LineSeriesOption | BarSeriesOption => {
        // 少量真实发生日用圆点标示，连续趋势维持原型的纯线条。
        const values = points.map((point) => point[item.measure]);
        if (stacked) {
          // 两种用量共用柱宽，峰值标签贴在该柱最后一个非零分段上。
          return {
            name: item.label,
            type: 'bar',
            stack: 'usage',
            barMaxWidth: 68,
            data: values,
            itemStyle: {
              color: ({ dataIndex }) =>
                dataIndex === peakIndex ? (item.peakColor ?? item.color) : item.color,
              borderRadius: index === series.length - 1 ? [5, 5, 0, 0] : 0,
            },
            label: {
              show: index === peakSeries,
              position: 'top',
              distance: 8,
              color: series[0]?.peakColor,
              fontWeight: 600,
              fontSize: 14,
              formatter: ({ dataIndex }) => (dataIndex === peakIndex ? valueText(peak) : ''),
            },
          };
        }
        const decimalSeries = Boolean(item.decimals);
        const sparse = values.filter((value) => value !== null && value > 0).length <= 4;
        return {
          name: item.label,
          type: 'line',
          data: values,
          connectNulls: false,
          step: item.step ? 'end' : undefined,
          symbol: 'circle',
          showSymbol: drillEnabled || decimalSeries || sparse,
          symbolSize: (_value, { dataIndex }) => {
            // 连续零值无需逐点标记，单日和耗时仍可识别。
            return decimalSeries || points.length === 1 || (values[dataIndex] ?? 0) > 0 ? 6 : 0;
          },
          itemStyle: { color: item.color },
          lineStyle: { color: item.color, type: item.dashed ? 'dashed' : 'solid', width: 2 },
          areaStyle: item.fill ? { color: item.color, opacity: item.fill } : undefined,
        };
      }),
    };
  }, [points, ring, dots, rank, stacked, ringSurface, series, drillEnabled]);

  useEffect(() => {
    // 容器宽度随侧栏和工作区变化，图表随容器重排。
    const element = host.current;
    if (!element) return;
    const instance = init(element, null, { renderer: 'svg' });
    chart.current = instance;
    let previousWidth = element.clientWidth;
    let previousHeight = element.clientHeight;
    const observer = new ResizeObserver(() => {
      // 初次观察并非尺寸变化，实际改变后结束旧坐标中的动效。
      if (element.clientWidth === previousWidth && element.clientHeight === previousHeight) return;
      previousWidth = element.clientWidth;
      previousHeight = element.clientHeight;
      stopDrawing.current?.();
      instance.resize();
    });
    observer.observe(element);
    return () => {
      // 路由离开后释放图表以及观察者。
      observer.disconnect();
      instance.dispose();
      chart.current = null;
    };
  }, []);

  useEffect(() => {
    const instance = chart.current;
    const element = host.current;
    if (!instance || !element) return;
    const reduce = matchMedia('(prefers-reduced-motion: reduce)');
    let sweep: Animation | undefined;
    let timer: number | undefined;

    /**
     * 结束当前图的短时动效，坐标轴及键盘入口仍在原处。
     */
    function clearDrawing() {
      sweep?.cancel();
      window.clearTimeout(timer);
      stopDrawing.current = undefined;
      if (element) delete element.dataset.overviewDrawing;
    }

    /**
     * 偏好或工作区尺寸改变时，直接交付当前统计结果。
     */
    function finishImmediately() {
      clearDrawing();
      instance?.clear();
      instance?.setOption(options, { notMerge: true });
    }

    const frame = requestAnimationFrame(() => {
      // 进入页面、切换范围和手动刷新只预约一次；无样本和静默回读直接渲染。
      const delay = hasData ? motion?.takeDelay(title) : undefined;
      if (delay === undefined || reduce.matches) {
        instance.setOption(options, { notMerge: true });
        if (!distribution && readingsGroup?.selected()) {
          // 后台回读时仍可对照同一日期。
          showDate(instance, points, readingsGroup.selected());
        }
        return;
      }
      const playback = drawingOptions(options, delay, width, !distribution);
      // 同步重建系列可重播初次绘制，画布尺寸和外层控件不变。
      instance.clear();
      instance.setOption(playback.options, { notMerge: true });
      element.dataset.overviewDrawing = 'true';
      stopDrawing.current = finishImmediately;
      if (!distribution) {
        // 趋势指示线与折线、时间柱共用起止时刻。
        sweep = sweepAxis(
          instance,
          marker.current,
          points.length,
          stacked ? 28 : 14,
          playback.duration,
          delay,
        );
      }
      timer = window.setTimeout(() => {
        clearDrawing();
        if (!reduce.matches) onSettled?.();
      }, delay + playback.duration);
    });

    /**
     * 系统中途开启减少动态效果，立即完成当前绘制。
     */
    function changeMotion() {
      if (reduce.matches) stopDrawing.current?.();
    }

    reduce.addEventListener('change', changeMotion);
    return () => {
      // 切换范围或卸载时取消旧动画，避免迟到效果覆盖真实新结果。
      cancelAnimationFrame(frame);
      reduce.removeEventListener('change', changeMotion);
      clearDrawing();
    };
  }, [
    options,
    motion,
    title,
    width,
    distribution,
    hasData,
    onSettled,
    points,
    readingsGroup,
    stacked,
  ]);

  useEffect(() => {
    // 分类环图、点图和排行没有日期轴，保留各自的读数逻辑。
    if (distribution || !readingsGroup) return;
    return readingsGroup.subscribe(reader, (range) => {
      const instance = chart.current;
      if (instance) showDate(instance, points, range);
    });
  }, [distribution, points, reader, readingsGroup]);

  useEffect(() => {
    // 明细只针对有记录的图点。取消订阅时保留其他图表事件。
    const instance = chart.current;
    if (!onDrill || !instance) return;
    /**
     * 将点击的序列和时间点还原为业务指标，只下钻有记录的分组。
     */
    const read = ({
      dataIndex,
      seriesIndex,
    }: {
      /** 点击的统计点在当前时间轴中的位置。 */
      dataIndex: number;
      /** 对应指标系列的位置，未命中时不下钻。 */
      seriesIndex?: number;
    }) => {
      const point = points[dataIndex],
        item = series[seriesIndex ?? -1];
      if (point && item && (point[item.measure] ?? 0) > 0) onDrill(item.measure, point);
    };
    instance.on('click', 'series', read);
    return () => {
      instance.off('click', read);
    };
  }, [onDrill, points, series]);

  /**
   * 方向键移动一格，Home 和 End 定位端点，Esc 关闭提示。
   */
  function readPoint(event: KeyboardEvent<HTMLDivElement>) {
    if (!width) return;
    if (event.key === 'Escape') {
      // 关闭当前提示并保留键盘焦点。
      event.preventDefault();
      clearPoint();
      return;
    }
    if (event.key === 'Enter' && position !== null && onDrill) {
      // 同一点的各状态仍可在数据表逐项选择，键盘图点进入第一个有记录的状态。
      const point = points[position];
      const item = series.find(({ measure }) => (point[measure] ?? 0) > 0);
      if (item) onDrill(item.measure, point);
      return;
    }
    const next = {
      ArrowLeft: position === null ? width - 1 : Math.max(0, position - 1),
      ArrowRight: position === null ? 0 : Math.min(width - 1, position + 1),
      Home: 0,
      End: width - 1,
    }[event.key];
    if (next === undefined) return;
    event.preventDefault();
    setActive(distribution ? series[next].measure : periodLabel(points[next]));
    if (distribution) {
      // 分类图键盘读数时同时高亮当前类别。
      chart.current?.dispatchAction({ type: 'downplay', seriesIndex: 0 });
      chart.current?.dispatchAction({ type: 'highlight', seriesIndex: 0, dataIndex: next });
    } else {
      // 键盘读取的真实区间与鼠标使用同一联动。
      readingsGroup?.select(reader, points[next]);
    }
    chart.current?.dispatchAction({ type: 'showTip', seriesIndex: 0, dataIndex: next });
  }

  /**
   * 结束读数时清理提示与对读屏器的临时播报。
   */
  function clearPoint() {
    setActive(null);
    readingsGroup?.clear(reader);
    chart.current?.dispatchAction({ type: 'hideTip' });
    if (distribution) {
      // 分类图退出辅助读数后恢复常态。
      chart.current?.dispatchAction({ type: 'downplay', seriesIndex: 0 });
    } else {
      // 趋势图的轴线提示独立于提示框，离开读数时一并关闭。
      chart.current?.dispatchAction({ type: 'updateAxisPointer', currTrigger: 'leave' });
    }
  }

  /**
   * 从实际绘图区读取日期，移到轴外时收起其他图的同日提示。
   */
  function followPointer(event: PointerEvent<HTMLDivElement>) {
    const instance = chart.current;
    const element = host.current;
    if (distribution || !readingsGroup || !instance || !element || event.pointerType === 'touch')
      return;
    const rect = element.getBoundingClientRect();
    const x = event.clientX - rect.left;
    const y = event.clientY - rect.top;
    if (!instance.containPixel({ gridIndex: 0 }, [x, y])) {
      // 移到坐标标签或留白时停止跨图读数。
      readingsGroup.clear(reader);
      return;
    }
    const index = instance.convertFromPixel({ xAxisIndex: 0 }, x);
    const range = points[Math.round(index)];
    if (range) readingsGroup.select(reader, range);
  }

  const point = position === null ? null : points[distribution ? 0 : position];
  const readings = distribution && position !== null ? [series[position]] : series;
  return (
    <div
      className={ring ? 'overview-plot is-ring' : 'overview-plot'}
      role="group"
      aria-label={title + '，使用左右方向键读数' + (onDrill ? '，按 Enter 查看明细' : '')}
      tabIndex={0}
      onKeyDown={readPoint}
      onBlur={clearPoint}
      onPointerMove={followPointer}
      onPointerLeave={() => readingsGroup?.clear(reader)}
    >
      {/* 图形内容的可访问数值由下方播报与数据表提供。 */}
      <div className="overview-chart-host" aria-hidden="true" ref={host} />
      {/* 时间指示线跟随当前图的实际坐标，鼠标和键盘仍由原入口接收。 */}
      {!distribution && <div className="overview-sweep" aria-hidden="true" ref={marker} />}
      <span className="sr-only" aria-live="polite">
        {point &&
          [
            periodLabel(point),
            ...readings.map(
              ({ label, measure, decimals }) => `${label} ${valueText(point[measure], decimals)}`,
            ),
          ].join('，')}
      </span>
    </div>
  );
}
