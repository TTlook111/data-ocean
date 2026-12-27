import { queryOptions, useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Button, Spin } from 'antd';
import { Fragment, type ComponentProps } from 'react';
import { api, ApiError } from '../../shared/api';
import { pollHeaders } from '../../shared/polling';
import { LoadingStatus } from '../../shared/LoadingIndicator';
import { QueryAnswer, activeState, statusText } from './QueryAnswer';
import { TURN_UNVERIFIED, turnKey, turnSnapshot, type TurnRead } from './workbenchRefresh';
import { QueryFeedbackSupplement } from './QueryFeedbackSupplement';
import type { Snapshot } from './types';
import styles from './query.module.css';

/**
 * 当前与历史轮次共享缓存及实时核权，读取不会再次执行查询。
 */
export function queryTurnOptions(source: string, id: string) {
  return queryOptions({
    queryKey: turnKey(source, id),
    queryFn: ({ signal, client, queryKey }): Promise<TurnRead> =>
      api<Snapshot>('/query/requests/' + id, {
        signal,
        // 断线后的轮次核对不能替用户续期。
        headers: client.getQueryData(queryKey) === undefined ? undefined : pollHeaders,
      }),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
}

/**
 * 单轮读取报告依据失效，或联合核对已撤下该轮快照。
 */
export function queryTurnHidden(error: unknown, read?: TurnRead) {
  return read === null || (error instanceof ApiError && error.code === 409301);
}

/**
 * 共用提交和查询进度的等待行，阶段文字更新时保持播报容器稳定。
 */
export function QueryProgress({
  children,
  announce = true,
  animate = false,
}: {
  /** 当前可见的提交反馈或实际查询阶段。 */
  children: string;
  /** 历史轮次跟随数据更新，当前操作才向辅助技术播报。 */
  announce?: boolean;
  /** 本次主动发送后才过渡阶段文字。 */
  animate?: boolean;
}) {
  return (
    <div className={styles.activity} role={announce ? 'status' : undefined}>
      {/* 指示器保持原位，文字变化只替换内部标签。 */}
      <Spin size="small" aria-hidden="true" />
      <span key={children} className={animate ? styles.progressEntry : undefined}>
        {children}
      </span>
    </div>
  );
}

/**
 * 一个轮次按原序展示问题、澄清、补充和当前可查看的答复。
 */
export function QueryTurn({
  row,
  onSelect,
  animateProgress,
  pendingStatus,
  ...actions
}: Omit<ComponentProps<typeof QueryAnswer>, 'historical'> & {
  /** 点选历史问题可把输入框和重查动作定位到该轮。 */
  onSelect?: () => void;
  /** 本次主动发送后才过渡阶段文字。 */
  animateProgress?: boolean;
  /** 原轮收到澄清的新快照前，保留真实的提交反馈。 */
  pendingStatus?: string;
}) {
  const cache = useQueryClient();
  const waiting = row.state === 'WAITING';
  const replies = row.clarifications ?? [];
  const running = activeState(row.state);
  const progress = running
    ? row.cancelRequested
      ? '正在核实停止状态'
      : row.state === 'EXECUTING' && row.executionState === 'UNKNOWN'
        ? '正在核实查询结果'
        : statusText[row.state]
    : pendingStatus;
  const awaitsFeedback =
    row.state === 'KNOWLEDGE_INSUFFICIENT' || row.state === 'TECHNICAL_FAILURE';
  return (
    <section className={styles.turn} aria-label={onSelect ? '历史问答' : '当前轮次'}>
      {/* 历史问题保留定位入口，正文仍显示对应的真实答案。 */}
      {onSelect ? (
        <button type="button" className={styles.questionLink} onClick={onSelect}>
          {row.question}
        </button>
      ) : (
        <p className={styles.question}>{row.question}</p>
      )}
      {/* 每次答复只展示一次，保留原来问答顺序，历史追问不重复播报。 */}
      {replies.map(({ prompt, answer }, index) => (
        <Fragment key={index}>
          {prompt && <p className={styles.clarification}>{prompt}</p>}
          <p className={styles.question}>{answer}</p>
        </Fragment>
      ))}
      {/* 当前等待的追问单独播报。旧快照继续读取单个追问和补充。 */}
      {row.clarification && (waiting || !replies.length) && (
        <p className={styles.clarification} role={waiting && !onSelect ? 'status' : undefined}>
          {row.clarification}
        </p>
      )}
      {!replies.length && row.supplement && <p className={styles.question}>{row.supplement}</p>}
      {/* 动效和实际阶段放在同一行，当前轮次只播报阶段文字。 */}
      {progress && (
        <QueryProgress announce={!onSelect} animate={animateProgress}>
          {progress}
        </QueryProgress>
      )}
      {!running && !waiting && (
        <QueryAnswer
          row={row}
          {...actions}
          historical={Boolean(onSelect)}
          onVerifyView={() =>
            cache.refetchQueries(
              { queryKey: turnKey(row.sourceId, row.id), exact: true },
              { throwOnError: true },
            )
          }
        />
      )}
      {/* 补充与问数澄清分别保存，入口随原问题的终态出现。 */}
      {(awaitsFeedback || (row.state === 'RESULT_DELIVERED' && row.result)) && (
        <QueryFeedbackSupplement key={row.id} requestId={row.id} awaitIntake={awaitsFeedback} />
      )}
    </section>
  );
}

/**
 * 历史快照读取必须按原请求核验来源和会话。
 */
export function HistoricalQueryTurn({
  id,
  source,
  conversationId,
  onSelect,
  onDownload,
  onDownloadChart,
}: {
  /** 会话列表中的原轮次编号。 */
  id: string;
  /** 当前实际打开的数据源。 */
  source: string;
  /** 当前会话，避免切换时使用到别的会话快照。 */
  conversationId: string;
  /** 将工作台切到本轮以继续提问或重查。 */
  onSelect: () => void;
  /** 每轮导出重新读取本轮结果。 */
  onDownload: () => void;
  /** 每轮图表导出沿用相同核权。 */
  onDownloadChart: () => void;
}) {
  const detail = useQuery(queryTurnOptions(source, id));
  const unverified = detail.data === TURN_UNVERIFIED;
  const row = turnSnapshot(detail.data);
  if (detail.isPending || (unverified && detail.isFetching)) {
    // 在时间线原来的位置等待，后续轮次不会替换此轮。
    return (
      <div className={styles.historyLoading}>
        <LoadingStatus>正在读取历史问答</LoadingStatus>
      </div>
    );
  }
  if (
    detail.isError ||
    row?.id !== id ||
    row.sourceId !== source ||
    row.conversationId !== conversationId
  ) {
    // 当前校验失败时，缓存里的旧问题和答案都不继续显示。
    const hidden = queryTurnHidden(detail.error, detail.data);
    const restricted =
      (!detail.isError && !unverified) ||
      (detail.error instanceof ApiError && [403003, 404001, 409005].includes(detail.error.code));
    return (
      <Alert
        showIcon
        type={hidden || restricted ? 'warning' : 'error'}
        title={
          hidden
            ? '该轮问答已不可回看。'
            : restricted
              ? '当前权限不足，无法读取该轮问数。'
              : '暂时无法读取该轮问数。'
        }
        action={
          hidden || restricted ? undefined : (
            <Button size="small" onClick={() => void detail.refetch()}>
              重试
            </Button>
          )
        }
      />
    );
  }
  return (
    <QueryTurn
      row={row}
      onSelect={onSelect}
      onDownload={onDownload}
      onDownloadChart={onDownloadChart}
    />
  );
}
