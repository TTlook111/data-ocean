import { Segmented } from 'antd';
import { useState, type ReactNode } from 'react';
import type { BarChart } from './bar';
import styles from './query.module.css';

/**
 * 分组明细与横向柱图使用同一份交付数据，长类目可换行，精确值始终可见。
 */
export function BarPanel({
  chart,
  table,
  verify,
}: {
  /** 同源原排序的分类和值。 */
  chart: BarChart;
  /** 复用当前答复的明细与截断提示。 */
  table: ReactNode;
  /** 工作台切换视图前按原轮次重新核权。 */
  verify?: () => Promise<void>;
}) {
  const [view, setView] = useState<'chart' | 'table'>('table');
  const [checking, setChecking] = useState(false);

  /**
   * 仅切换展示方式，权限失效时由工作台撤下整个结果。
   */
  async function change(next: 'chart' | 'table') {
    if (checking) return;
    setChecking(true);
    try {
      // 权限检查沿用原轮次查询缓存，不创建新问数。
      await verify?.();
      setView(next);
    } catch {
      // 不切换到未经核权的视图，轮次读取组件会撤下旧数据并报告错误。
      return;
    } finally {
      // 允许继续切换已核验的视图。
      setChecking(false);
    }
  }

  return (
    <div className={styles.trendPanel}>
      {/* 沿用趋势图的切换位置，展示实际分组字段和计量单位。 */}
      <div className={styles.trendToolbar}>
        <Segmented<'chart' | 'table'>
          size="small"
          aria-label="图表显示方式"
          value={view}
          disabled={checking}
          options={[
            { label: '表格', value: 'table' },
            { label: '柱状图', value: 'chart' },
          ]}
          onChange={(next) => void change(next)}
        />
        <span>
          {chart.title}
          {chart.truncated && ' · 结果已截断'}
        </span>
      </div>
      {view === 'table' ? (
        table
      ) : (
        <ol className={styles.bars} aria-label={chart.title} tabIndex={0}>
          {chart.rows.map((row, index) => (
            <li key={index}>
              <span>{row.label}</span>
              {/* 条形只承担比例比较，读屏直接使用两侧原文。 */}
              <span className={styles.barTrack} aria-hidden="true">
                <i style={{ left: chart.zero * 100 + '%' }} />
                <b
                  data-negative={row.negative || undefined}
                  style={{ left: row.start * 100 + '%', width: row.width * 100 + '%' }}
                />
              </span>
              <span>{row.value ?? '空值'}</span>
            </li>
          ))}
        </ol>
      )}
    </div>
  );
}
