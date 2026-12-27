import { MessageOutlined } from '@ant-design/icons';
import { Alert, App, Button, Form, Input, Modal, Tag } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { ApiError } from '../../shared/api';
import { pollingRead } from '../../shared/polling';
import { displayTime } from '../../shared/Records';
import { isSupplementPending, statusLabels, type FeedbackSupplementEntry } from '../feedback/types';
import styles from './query.module.css';
import { useFeedbackCommand } from '../feedback/useFeedbackCommand';

/**
 * 当前原问题上本人可见的补充和处理进度。
 */
type SupplementState = {
  /** 本次补充写入使用的原事项版本。 */
  version: number;
  /** 主事项当前进度。 */
  status: string;
  /** 当前能否补充或回复。 */
  canSubmit: boolean;
  /** 本人原问题的请求与回复。 */
  entries: FeedbackSupplementEntry[];
};

/**
 * 提醒需补充、处理中和已解决使用工作台已有的状态色。
 */
const progressColors: Record<string, string> = {
  PENDING_SUPPLEMENT: 'warning',
  IN_PROGRESS: 'processing',
  RESOLVED: 'success',
};

/**
 * 原问题有可见反馈时就近显示补充，普通问数没有额外面板。
 */
export function QueryFeedbackSupplement({
  requestId,
  awaitIntake,
}: {
  /** 允许补充说明的原问编号。 */
  requestId: string;
  /** 是否仍需等待原线索形成反馈事项。 */
  awaitIntake: boolean;
}) {
  const path = `/query/requests/${requestId}/feedback-supplements`;
  const key = ['feedback-supplement', requestId];
  const cache = useQueryClient();
  const { message } = App.useApp();
  const [draft, setDraft] = useState<{
    /** 取消只关闭弹窗，保留同一原问、同一补充请求的草稿。 */
    open: boolean;
    /** 草稿所属的原问编号。 */
    requestId: string;
    /** 开始填写补充时的并发版本。 */
    version: number;
    /** 准备回复的待补充请求。 */
    pending?: FeedbackSupplementEntry;
    /** 仅可提交给本次补充对象的原文。 */
    answer: string;
  }>();
  const [busy, setBusy] = useState(false);
  const [stale, setStale] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const state = useQuery({
    queryKey: key,
    queryFn: pollingRead<SupplementState | null>(path),
    retry: false,
    refetchOnWindowFocus: 'always',
    refetchInterval: (query) => {
      // 待处理和等待入队的原问就近刷新，失权时停止主动重试。
      if (query.state.error) return false;
      return query.state.data
        ? ['RESOLVED', 'CLOSED_OTHER'].includes(query.state.data.status)
          ? false
          : 6000
        : awaitIntake
          ? 6000
          : false;
    },
  });
  const { uncertain, send } = useFeedbackCommand(state.refetch);
  const value = state.data;
  if (state.isError || !value || !Array.isArray(value.entries)) return null;
  const pending = value.entries.find(isSupplementPending);
  // 当前待回复排在前面，已结束记录继续保留原展示顺序。
  const entries = pending
    ? [pending, ...value.entries.filter((entry) => entry !== pending)]
    : value.entries;
  // 主动补充没有请求编号，和任何指定请求都不能共用正文。
  const sameTarget = draft?.requestId === requestId && draft.pending?.id === pending?.id;
  const canSubmit =
    !stale && Boolean(draft?.answer.trim()) && (uncertain || (value.canSubmit && sameTarget));
  // 提交结果未确认时优先核对原命令，避免同时给出失效和重试两种操作提示。
  const targetChanged = !sameTarget && !uncertain;
  const notice = targetChanged
    ? draft?.pending
      ? '这条补充请求已结束'
      : '已有新的补充请求，请重新打开回复'
    : error;

  /**
   * 未确认的提交只核对原命令，普通编辑按当前请求恢复或新建草稿。
   */
  const openDraft = () => {
    if (uncertain && draft) {
      // 保留实际发出的请求、版本和正文，避免把重试显示为新回复。
      setDraft({ ...draft, open: true });
      return;
    }
    setDraft({
      open: true,
      requestId,
      version: value.version,
      pending,
      answer: sameTarget ? draft.answer : '',
    });
    setError(null);
    setStale(false);
  };

  /**
   * 表单保存用户原话，版本冲突后须主动核对当前请求。
   */
  async function submit() {
    if (!draft?.open || busy || !canSubmit) return;
    const body = {
      expectedVersion: draft.version,
      supplementId: draft.pending?.id,
      answer: draft.answer.trim(),
    };
    setError(null);
    setBusy(true);
    try {
      await send(path, body, 'query.view');
      await cache.invalidateQueries({ queryKey: key });
      setDraft(undefined);
      message.success('已提交补充');
    } catch (failure) {
      if (failure instanceof ApiError) {
        // 明确失败可改草稿，版本冲突则保留原文重新读取。
        if (failure.code === 409001) setStale(true);
        setError(failure.message);
      } else {
        setError('提交结果暂未确认，可核对并重试');
      }
    } finally {
      setBusy(false);
    }
  }

  /**
   * 冲突重读只更新同一补充对象的版本和提示，不替换用户正在编辑的正文。
   */
  async function reload() {
    const { data: current, isError } = await state.refetch();
    // 读取失败不能把缓存中的旧版本当成最新结果。
    if (isError || !current?.canSubmit) return;
    const latestPending = current.entries.find(isSupplementPending);
    // 保留等待重读期间继续输入的文字。
    setDraft((previous) => {
      // 已关闭或已切换的表单不接收本次重读结果。
      if (!previous?.open || previous.pending?.id !== latestPending?.id) return previous;
      return { ...previous, version: current.version, pending: latestPending };
    });
    setStale(false);
    setError(null);
  }

  return (
    <section className={styles.feedbackProgress} aria-label="反馈进度与业务补充">
      {/* 主事项进度和当前可办动作固定在卡片顶部。 */}
      <header className={styles.feedbackProgressHeader}>
        <div className={styles.feedbackProgressTitle}>
          <MessageOutlined aria-hidden />
          <strong>反馈进度</strong>
          <Tag className={styles.feedbackProgressTag} color={progressColors[value.status]}>
            {statusLabels[value.status] ?? value.status}
          </Tag>
        </div>
        {/* 当前需要回复或核对时突出唯一操作，主动补充保持次要层级。 */}
        {(value.canSubmit || uncertain) && (
          <Button
            size="small"
            type={pending || uncertain ? 'primary' : 'default'}
            onClick={openDraft}
          >
            {uncertain ? '核对上次提交' : pending ? '回复补充请求' : '补充业务说明'}
          </Button>
        )}
      </header>
      {/* 补充记录先说明结果，已结束要求使用历史标签。 */}
      {entries.length > 0 && (
        <ul className={styles.feedbackProgressEntries} aria-label="补充记录">
          {entries.map((entry) => {
            // 结束时间反映实际处置，待回复时沿用请求时间。
            const time = entry.disposedAt ?? entry.answeredAt ?? entry.requestedAt;
            const entryStatus = entry.disposedAt
              ? entry.disposition === 'WITHDRAWN'
                ? '补充请求已撤回'
                : '补充请求已结束'
              : entry.answeredAt
                ? '已补充'
                : '补充请求';
            const ended = !isSupplementPending(entry);

            return (
              <li key={entry.id} className={styles.feedbackProgressEntry} data-pending={!ended}>
                <div className={styles.feedbackProgressEvent}>
                  <strong>{entryStatus}</strong>
                  {time && <time dateTime={time}>{displayTime(time)}</time>}
                </div>
                {entry.prompt && (
                  <p className={styles.feedbackProgressText}>
                    {ended && <span>原补充要求</span>}
                    {entry.prompt}
                  </p>
                )}
                {entry.answeredAt && entry.answer && (
                  <p className={styles.feedbackProgressText}>
                    {entry.prompt && <span>你的补充</span>}
                    {entry.answer}
                  </p>
                )}
              </li>
            );
          })}
        </ul>
      )}
      {/* 弹窗始终展示打开时的补充对象，卡片轮询不能把正在编辑的正文转交给新请求。 */}
      {draft?.open && draft.requestId === requestId && (
        <Modal
          centered
          open
          title={uncertain ? '核对上次提交' : '补充业务说明'}
          okText={uncertain ? '核对并重试' : '提交补充'}
          cancelText="取消"
          mask={{ closable: false }}
          confirmLoading={busy}
          okButtonProps={{ disabled: !canSubmit }}
          onOk={() => void submit()}
          onCancel={() => {
            // 提交期间保持原表单可见，取消编辑时保留草稿归属。
            if (!busy) setDraft({ ...draft, open: false });
          }}
        >
          {/* 请求时间帮助辨别内容相似的两次补充，主动说明无需引用。 */}
          {draft.pending && (
            <blockquote className={styles.feedbackRequest} data-pending={sameTarget}>
              <div className={styles.feedbackProgressEvent}>
                <strong>{sameTarget ? '补充请求' : '原补充要求'}</strong>
                <time dateTime={draft.pending.requestedAt}>
                  {displayTime(draft.pending.requestedAt)}
                </time>
              </div>
              {draft.pending.prompt && (
                <p id="feedback-supplement-prompt" className={styles.feedbackProgressText}>
                  {draft.pending.prompt}
                </p>
              )}
            </blockquote>
          )}
          {/* 失效后只提示当前能做的事，未知结果仍由原命令核对。 */}
          {notice && (
            <Alert
              className={styles.feedbackAlert}
              type={targetChanged ? 'info' : 'warning'}
              title={notice}
              showIcon
              action={
                stale && sameTarget ? (
                  <Button size="small" onClick={() => void reload()}>
                    读取最新请求
                  </Button>
                ) : undefined
              }
            />
          )}
          {/* 正文关联本次要求，用户进入输入框时可以一并核对。 */}
          <Form layout="vertical">
            <Form.Item label="业务补充说明" htmlFor="query-feedback-supplement">
              <Input.TextArea
                id="query-feedback-supplement"
                className={styles.feedbackAnswer}
                aria-describedby={draft.pending?.prompt ? 'feedback-supplement-prompt' : undefined}
                autoFocus
                autoSize={{ minRows: 4, maxRows: 6 }}
                maxLength={1000}
                disabled={busy || uncertain || !sameTarget}
                value={draft.answer}
                onChange={(event) => setDraft({ ...draft, answer: event.target.value })}
              />
            </Form.Item>
          </Form>
        </Modal>
      )}
    </section>
  );
}
