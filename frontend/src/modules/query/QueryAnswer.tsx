import {
  BookOutlined,
  DownloadOutlined,
  PictureOutlined,
  ReloadOutlined,
  TableOutlined,
} from '@ant-design/icons';
import { Alert, Button, Spin } from 'antd';
import { useId, useState } from 'react';
import type { QueryResult, Snapshot } from './types';
import { TrendPanel } from './TrendChart';
import { BarPanel } from './BarPanel';
import { barsFromResult } from './bar';
import { AnswerRating } from './AnswerRating';
import { QueryIconButton } from './QueryIconButton';
import { trendFromResult } from './trend';
import styles from './query.module.css';

/**
 * 只展示当前可核验的请求和真实数据库结果。
 */
export const statusText: Record<string, string> = {
  QUEUED: '等待处理',
  RETRIEVING: '正在理解问题和检索知识',
  GENERATING: '正在确定查询条件',
  CHECKING: '正在复核口径和查询权限',
  EXECUTING: '正在查询数据',
  FINALIZING: '正在核对查询结果',
  WAITING: '需要补充条件',
  PERMISSION_DENIED: '当前权限不允许交付所请求的信息。',
  OUT_OF_SCOPE: '该问题超出了当前问数范围。',
  KNOWLEDGE_DELIVERED: '当前知识章节不可读取。',
  KNOWLEDGE_INSUFFICIENT: '已发布知识还不足以确认本次查询口径。',
  RESOURCE_EXCEEDED: '本次查询超过可用资源上限。',
  TECHNICAL_FAILURE: '本次查询未能完成。',
  USER_CANCELLED: '问数已取消。',
  WAIT_EXPIRED: '补充条件的等待时间已到，请重新提问。',
};

/**
 * 这些阶段允许用户请求停止并订阅进度。
 */
export function activeState(state?: string) {
  return Boolean(
    state &&
    ['QUEUED', 'RETRIEVING', 'GENERATING', 'CHECKING', 'EXECUTING', 'FINALIZING'].includes(state),
  );
}

/**
 * 解释继续订阅，它的状态变化不影响首屏结果。
 */
export function explaining(row?: Snapshot) {
  return row?.explanation?.status === 'QUEUED' || row?.explanation?.status === 'GENERATING';
}

const dateTime = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'medium' });

/**
 * 单值首答只使用本轮可见快照的列义、原值和单位，保留源库的数值精度。
 */
function formatMetricAnswer({ columns, rows, unit }: QueryResult): string | null {
  if (
    columns.length !== 1 ||
    columns[0].name !== 'value' ||
    rows.length !== 1 ||
    rows[0].length !== 1
  ) {
    // 明细和时序结果继续由表格或趋势图展示。
    return null;
  }
  const value = rows[0][0];
  if (value === null) {
    // 缺少快照时保留空值含义，不能附单位或读作零。
    return columns[0].label + '暂无数据。';
  }
  const suffix = unit?.trim() ? ' ' + unit : '';
  return `本次查询的${columns[0].label}为 ${value}${suffix}。`;
}

/**
 * 业务结果先于细节和同版证据，拒绝和取数未知各自说明。
 */
export function QueryAnswer({
  row,
  onRequery,
  onDownload,
  onDownloadChart,
  onVerifyView,
  onExplainAgain,
  onStopExplanation,
  onResultEntry,
  historical = false,
}: {
  /** 当前已授权的轮次。 */
  row: Snapshot;
  /** 基于原问题重新发起一条查询。 */
  onRequery?: () => void;
  /** 重新核权后导出本次可见数据。 */
  onDownload: () => void;
  /** 按实际结果与当前授权导出图表图片。 */
  onDownloadChart?: () => void;
  /** 切换分类视图前按当前账号回读同一轮次。 */
  onVerifyView?: () => Promise<void>;
  /** 对同一结果创建新的解释修订。 */
  onExplainAgain?: () => void;
  /** 停止当前解释，保留已交付的数据。 */
  onStopExplanation?: () => void;
  /** 真实结果节点首次出现时由当前工作台标记入场。 */
  onResultEntry?: (result: HTMLDivElement | null) => void;
  /** 历史答复默认优先展示结果正文。 */
  historical?: boolean;
}) {
  const [panel, setPanel] = useState<'data' | 'basis' | null>(null);
  const [historyRatingRequested, setHistoryRatingRequested] = useState(false);
  const panelId = useId();
  const result = row.result;
  if (row.state === 'KNOWLEDGE_DELIVERED' && row.knowledge && row.evidence) {
    // 已核验的正式原文以纯文本显示，保留章节定位，不出现查询导出或 SQL 操作。
    return (
      <article className={styles.answer} aria-label="知识答复">
        <p className={styles.explanation}>{row.knowledge}</p>
        <div className={styles.explanationState}>
          <BookOutlined aria-hidden /> {row.evidence.title} · 第 {row.evidence.revision} 版 · 第{' '}
          {row.evidence.fragment + 1} 节
        </div>
      </article>
    );
  }
  if (!result) {
    const info =
      row.state === 'RESULT_DELIVERED' ? '本次结果已超过保留期。' : statusText[row.state];
    return (
      <Alert
        className={historical ? styles.historyNotice : undefined}
        showIcon
        type={row.state === 'PERMISSION_DENIED' ? 'warning' : 'info'}
        title={row.failureDetail ?? info}
        description={
          !row.failureDetail && row.executionState === 'UNKNOWN'
            ? '无法确认源端执行状态。'
            : undefined
        }
        action={
          row.executionState !== 'UNKNOWN' && onRequery ? (
            <Button size="small" icon={<ReloadOutlined aria-hidden />} onClick={onRequery}>
              重新查询
            </Button>
          ) : undefined
        }
      />
    );
  }
  const metricAnswer = formatMetricAnswer(result);
  const trend = trendFromResult(result);
  const bars = barsFromResult(result);
  // 两期对比与趋势同样先给结论，再展示已核验的基础数据。
  const leadingExplanation = trend || result.columns[0]?.name === 'comparison_month';
  const explanation = row.explanation?.status === 'COMPLETED' ? row.explanation.text?.trim() : null;
  const thinking = explaining(row);
  const explanationStatus = row.explanation?.status;
  const block = row.explanation?.blockedReason;
  const canExplainAgain =
    !block &&
    (explanationStatus === 'NOT_GENERATED' ||
      explanationStatus === 'FAILED' ||
      explanationStatus === 'STOPPED');
  const hasBasis = Boolean(row.evidence || result.scope || row.sql);
  // 历史评价仍只在第一次与对应回答交互时读取。
  const requestHistoryRating =
    historical && row.answerRef && !historyRatingRequested
      ? () => setHistoryRatingRequested(true)
      : undefined;
  const table = (
    <div className={styles.tableScroll}>
      <table className={styles.table}>
        <thead>
          <tr>
            {result.columns.map((column, index) => (
              <th scope="col" key={index}>
                {column.label}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {result.rows.map((values, index) => (
            <tr key={index}>
              {values.map((value, position) => (
                <td key={position}>{value ?? '空值'}</td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
      {!result.rows.length && <p className={styles.emptyRows}>当前条件下没有记录。</p>}
      {result.truncated && <p className={styles.emptyRows}>结果已截断，显示前 2,000 行。</p>}
    </div>
  );
  const resultActions = (
    <div className={styles.answerActions} role="group" aria-label="结果操作">
      {metricAnswer && (
        <QueryIconButton
          label="数据明细"
          icon={<TableOutlined aria-hidden />}
          aria-expanded={panel === 'data'}
          aria-controls={panelId + '-data'}
          onClick={() => setPanel(panel === 'data' ? null : 'data')}
        />
      )}
      {hasBasis && (
        <QueryIconButton
          label="查询依据"
          className={styles.basisButton}
          icon={<BookOutlined aria-hidden />}
          aria-expanded={panel === 'basis'}
          aria-controls={panelId + '-basis'}
          onClick={() => setPanel(panel === 'basis' ? null : 'basis')}
        />
      )}
      <QueryIconButton
        label="导出 CSV"
        icon={<DownloadOutlined aria-hidden />}
        onClick={onDownload}
      />
      {(trend || bars) && onDownloadChart && (
        <QueryIconButton
          label="导出图表"
          icon={<PictureOutlined aria-hidden />}
          onClick={onDownloadChart}
        />
      )}
      {onRequery && (
        <QueryIconButton
          label="重新查询"
          icon={<ReloadOutlined aria-hidden />}
          onClick={onRequery}
        />
      )}
    </div>
  );
  // 查询时间只占工具行的辅助位置，不插入回答正文或直播区域。
  const queryTime = row.executedAt && (
    <time className={styles.queryTime} dateTime={row.executedAt}>
      {dateTime.format(new Date(row.executedAt))}
    </time>
  );
  return (
    <article
      className={styles.answer}
      aria-label="查询结果"
      data-historical={historical || undefined}
      data-details-open={panel !== null || undefined}
      onPointerEnter={requestHistoryRating}
      onFocus={requestHistoryRating}
    >
      {/* 只播报结果变化，评价表单在独立的区域处理反馈。 */}
      <div
        ref={onResultEntry}
        aria-live={historical ? undefined : 'polite'}
        className={metricAnswer && thinking ? styles.pendingMetric : undefined}
      >
        {/* 先交付单值，同修订的完整说明到达后在原位更新这一句。 */}
        {metricAnswer ? (
          <h2 className={styles.metric}>{explanation || metricAnswer}</h2>
        ) : (
          <>
            {/* 日序列的已交付结论先于图表，普通明细沿用原有说明位置。 */}
            {leadingExplanation && explanation && (
              <p className={styles.trendSummary}>{explanation}</p>
            )}
            {trend ? (
              <TrendPanel trend={trend} />
            ) : bars ? (
              <BarPanel chart={bars} table={table} verify={onVerifyView} />
            ) : (
              table
            )}
            {!leadingExplanation && explanation && (
              <p className={styles.explanation}>{explanation}</p>
            )}
          </>
        )}
        {/* 混合问题将同一正式章节与实际结果一起呈现。 */}
        {row.knowledge && row.evidence && (
          <details open>
            <summary>
              <BookOutlined aria-hidden /> {row.evidence.title} · 第 {row.evidence.revision} 版 · 第{' '}
              {row.evidence.fragment + 1} 节
            </summary>
            <p className={styles.explanation}>{row.knowledge}</p>
          </details>
        )}
        {/* 已交付结果的说明等待使用行内动效，停止入口留在原处。 */}
        {thinking && (
          <div className={styles.explanationState} role={historical ? undefined : 'status'}>
            <Spin size="small" aria-hidden="true" />
            {explanationStatus === 'QUEUED' ? '说明排队中' : '正在生成说明'}
            {onStopExplanation && (
              <Button type="text" size="small" onClick={onStopExplanation}>
                停止说明
              </Button>
            )}
          </div>
        )}
        {/* 后端返回的原因优先显示，存在限制时没有生成或重试动作。 */}
        {(block || explanationStatus === 'UNAVAILABLE') && (
          <div className={styles.explanationState}>{block ?? '当前数据源未启用结果说明'}</div>
        )}
        {canExplainAgain && (
          <div className={styles.explanationState}>
            {explanationStatus === 'NOT_GENERATED'
              ? '尚未生成结果说明'
              : explanationStatus === 'FAILED'
                ? '结果说明生成失败'
                : '已停止说明'}
            {onExplainAgain && (
              <Button type="link" size="small" onClick={onExplainAgain}>
                {explanationStatus === 'NOT_GENERATED' ? '生成说明' : '重试说明'}
              </Button>
            )}
          </div>
        )}
      </div>
      {/* 工具占位固定，鼠标移开或重试说明时保留已有草稿和面板。 */}
      <div>
        {row.answerRef ? (
          <AnswerRating
            key={row.answerRef.answerId + ':' + row.answerRef.answerRevision}
            {...row.answerRef}
            sourceId={row.sourceId}
            resultActions={resultActions}
            queryTime={queryTime}
            enabled={!historical || historyRatingRequested}
          />
        ) : (
          <div className={styles.answerFooter}>
            <div className={styles.answerToolbar}>
              {resultActions}
              {queryTime}
            </div>
          </div>
        )}
        {/* 明细和依据仍在原答复附近展开。 */}
        {metricAnswer && (
          <div id={panelId + '-data'} className={styles.answerPanel} hidden={panel !== 'data'}>
            {table}
          </div>
        )}
        {hasBasis && (
          <div id={panelId + '-basis'} className={styles.answerPanel} hidden={panel !== 'basis'}>
            <div className={styles.basis}>
              {row.evidence && (
                <div className={styles.basisVersion}>
                  <strong>{row.evidence.title}</strong>
                  <span>
                    r{row.evidence.revision} · 片段 {row.evidence.fragment + 1}
                  </span>
                </div>
              )}
              {result.scope && <p>{result.scope}</p>}
              {row.sql && (
                <details className={styles.sql}>
                  <summary>查看 SQL</summary>
                  <pre>{row.sql}</pre>
                </details>
              )}
            </div>
          </div>
        )}
      </div>
    </article>
  );
}
