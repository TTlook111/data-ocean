import { useMemo, useRef } from 'react';
import type { DashboardRange } from './types';

/** 主图先起笔，其余实际出现的图按阅读顺序跟上。 */
export const trendDrawDuration = 2250;
const panelDelay = 110;

/**
 * 同一页面的趋势图只用真实统计区间传递读数。
 */
function createReadings() {
  const readers = new Map<string, (range?: DashboardRange) => void>();
  let selection:
    | {
        /** 发起联动的图表编号。 */
        origin: string;
        /** 需要其他图表同步定位的统计区间。 */
        range: DashboardRange;
      }
    | undefined;

  /**
   * 仅更新同页的其他趋势图，保留发起图自己的原生提示。
   */
  function notify(origin: string, range?: DashboardRange) {
    for (const [id, read] of readers) {
      // 同一个图既是入口又是读数源，避免把同步动作发回自己。
      if (id !== origin) read(range);
    }
  }

  /**
   * 鼠标和键盘只在实际统计区间发生变化时联动。
   */
  function select(origin: string, range: DashboardRange) {
    if (
      selection?.origin === origin &&
      selection.range.fromDate === range.fromDate &&
      selection.range.toDate === range.toDate
    )
      return;
    selection = { origin, range };
    notify(origin, range);
  }

  /**
   * 只有当前发起图退出读数时才收起其他图的提示。
   */
  function clear(origin: string) {
    if (selection?.origin !== origin) return;
    selection = undefined;
    notify(origin);
  }

  /**
   * 订阅在图表卸载时释放，退出来源时清除其他图的关联提示。
   */
  function subscribe(id: string, read: (range?: DashboardRange) => void) {
    readers.set(id, read);
    if (selection && selection.origin !== id) read(selection.range);
    return () => {
      readers.delete(id);
      clear(id);
    };
  }

  return { select, clear, subscribe, selected: () => selection?.range };
}

/**
 * 统计范围或手动刷新变化时开始一轮可重复的绘制，静默轮询共享原轮次。
 */
export function useOverviewMotion(scope: string, replay: number) {
  const readings = useMemo(createReadings, []);
  const playback = useRef<
    | {
        /** 本轮动画所属的统计范围。 */
        scope: string;
        /** 触发重新播放的刷新序号。 */
        replay: number;
        /** 本轮已开始绘制的图表标题集合。 */
        drawn: Set<string>;
      }
    | undefined
  >(undefined);
  return useMemo(() => {
    /**
     * 同一轮仅播放一次，收起明细或重挂载图表时沿用已完成的结果。
     */
    function takeDelay(title: string) {
      if (playback.current?.scope !== scope || playback.current.replay !== replay) {
        // 等首张图真实开始绘制再创建本轮顺序，未读出的范围不占用序号。
        playback.current = { scope, replay, drawn: new Set() };
      }
      const { drawn } = playback.current;
      if (drawn.has(title)) return undefined;
      const delay = drawn.size * panelDelay;
      drawn.add(title);
      return delay;
    }

    return { readings, takeDelay };
  }, [readings, scope, replay]);
}

/** 同页各图获得本轮刷新节奏和读数联动。 */
export type OverviewMotion = ReturnType<typeof useOverviewMotion>;
