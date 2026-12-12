import { Alert, Checkbox, Modal } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { Link } from 'react-router';
import { api, mutation, queryString } from '../../shared/api';
import { ReadState, Status, readErrorMessage } from '../../shared/Records';
import type { Page } from '../../shared/contracts';
import type { PublicationBatch } from '../knowledge/KnowledgeBatchActions';
import { releaseStates, type KnowledgeDocument, type ReleaseTask } from '../knowledge/types';
import type { FeedbackChapter } from './types';
import type { IssueDetail } from './types';
import { useFeedbackCommand } from './useFeedbackCommand';

/** 文档对应这一轮待发布的精确修订及准备任务。 */
type PublishRow = {
  /** 受影响的知识文档编号。 */
  documentId: string;
  /** 核对发布范围时显示的文档名。 */
  title: string;
  /** 本轮办理确认的确切修订。 */
  revisionId: string;
  /** 该修订已关联的发布准备任务。 */
  task?: ReleaseTask;
};

/** 单份发布仍沿用知识发布服务的实际生效回执。 */
type Publication = {
  /** 知识服务返回的切换状态。 */
  state: string;
  /** 切换后当前生效的版本绑定。 */
  active: {
    /** 生效版本的绑定编号。 */
    id: string;
    /** 该版本所属的发布批次。 */
    batchId: string | null;
  } | null;
};

/**
 * 复用知识模块的标准题、构建和发布校验，在反馈里固定本批范围并接续原问复验。
 */
export function FeedbackPublication({
  detail,
  chapters,
  close,
  refresh,
}: {
  /** 本次发布所服务的反馈事项。 */
  detail: IssueDetail;
  /** 应一并发布的受影响章节。 */
  chapters: FeedbackChapter[];
  /** 退出发布核对。 */
  close: () => void;
  /** 切换后重新取得办理状态。 */
  refresh: () => Promise<unknown>;
}) {
  const source = detail.issue.sourceId;
  const root = '/knowledge/sources/' + source;
  const batchPath = root + '/publication-batches';
  const pending = chapters.filter((item) => item.bindingId == null);
  const ids = [...new Set(pending.map((item) => item.documentId))];
  const key = pending.map((item) => [item.documentId, item.chapterIndex, item.confirmedRevisionId]);
  const preparation = useQuery({
    queryKey: ['feedback-publication-preparation', source, key],
    queryFn: async () =>
      Promise.all(
        ids.map(async (documentId): Promise<PublishRow> => {
          const rows = pending.filter((item) => item.documentId === documentId);
          const [document, tasks] = await Promise.all([
            api<KnowledgeDocument>(root + '/documents/' + documentId),
            api<Page<ReleaseTask>>(
              root + '/releases?' + queryString({ documentId, pageSize: 100 }),
            ),
          ]);
          const revision = document.document.confirmedRevisionId ?? '';
          const reviewed = rows.some((item) => item.confirmedRevisionId === revision);
          const current = reviewed
            ? tasks.items.filter((task) => task.documentRevisionId === revision)
            : [];
          // 已切换但回告未登记时，从正式发布任务恢复原批次。
          const task =
            current.find((item) => item.status === 'PUBLISHED') ??
            current.find((item) => item.status === 'READY_TO_PUBLISH') ??
            current.find((item) => item.status !== 'CANCELED');
          return {
            documentId,
            title: rows[0].title,
            revisionId: task?.documentRevisionId ?? revision,
            task,
          };
        }),
      ),
    enabled: ids.length > 0,
    retry: false,
    refetchOnWindowFocus: true,
  });
  const [checked, setChecked] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const publishAttempt = useRef<
    | {
        /** 该次发布对应的来源与任务路径。 */
        path: string;
        /** 上次提交内容的序列化快照。 */
        body: object;
        /** 输入未变时沿用的发布命令编号。 */
        command: string;
      }
    | undefined
  >(undefined);
  const attach = useFeedbackCommand(refresh);
  const rows = preparation.data ?? [];
  const tasks = rows.flatMap((item) => (item.task ? [item.task] : []));
  const allPublished = tasks.length > 0 && tasks.every((item) => item.status === 'PUBLISHED');
  const ready =
    ids.length > 0 &&
    tasks.length === ids.length &&
    (allPublished || tasks.every((item) => item.status === 'READY_TO_PUBLISH'));

  /**
   * 已实际提交的发布只回读并关联当前事项，未知结果沿用同一发布命令。
   */
  async function publish() {
    if (busy || !ready || !checked) return;
    setBusy(true);
    setError('');
    try {
      if (!allPublished) {
        const first = tasks[0];
        const members = tasks.map((task) => ({ taskId: task.id, expectedVersion: task.version }));
        const base = tasks.length === 1 ? root + '/releases/' + first.id : batchPath;
        if (!publishAttempt.current) {
          const preview = await api<{
            /** 当前候选及核对范围对应的确认凭据。 */
            reviewToken: string | null;
          }>(base + '/impact-preview', {
            method: 'POST',
            body:
              tasks.length === 1
                ? { action: 'PUBLISH', expectedVersion: first.version }
                : { members },
          });
          if (!preview.reviewToken) throw new Error('正式发布范围尚未通过核对，请回看对应发布任务');
          publishAttempt.current = {
            path: tasks.length === 1 ? base + '/publish' : base,
            body: {
              ...(tasks.length === 1 ? { expectedVersion: first.version } : { members }),
              reviewToken: preview.reviewToken,
            },
            command: crypto.randomUUID(),
          };
        }
        const request = publishAttempt.current;
        await mutation(request.path, 'POST', request.body, 'releases.publish', request.command);
        publishAttempt.current = undefined;
      }
      const published = await Promise.all(
        tasks.map((task) => api<Publication>(root + '/releases/' + task.id + '/publication')),
      );
      const versions = published.flatMap((item) => (item.active ? [item.active] : []));
      if (
        published.some((item) => item.state !== 'PUBLISHED') ||
        versions.length !== tasks.length
      ) {
        throw new Error('发布结果待核实，请从发布任务核对生效状态');
      }
      const batchId = tasks.length > 1 ? versions[0].batchId : null;
      if (batchId) {
        const batch = await api<PublicationBatch>(batchPath + '/' + batchId);
        if (batch.status !== 'PUBLISHED') throw new Error('整批发布尚未完成核实');
      }
      await attach.send(
        '/feedback/issues/' + detail.issue.id + '/knowledge-results',
        {
          expectedVersion: detail.version,
          bindingId: versions[0].id,
          bindingIds: versions.map((item) => item.id),
          batchId,
          summary: '已确认并发布：' + rows.map((item) => item.title).join('、'),
          checkMethod: '按本事项已确认的受影响正文及治理依据覆盖原问题',
        },
        'feedback.process',
      );
      await refresh();
      close();
    } catch (failure) {
      setError(failure instanceof Error ? readErrorMessage(failure) : '发布结果暂时无法核对');
      // 若切换已经成功，刷新会提供来自正式任务的同一组实际回执。
      void preparation.refetch();
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      centered
      rootClassName="feedback-dialog-root"
      width={640}
      className="feedback-reference-dialog feedback-publication-dialog"
      title="核对发布范围"
      onCancel={close}
      onOk={() => void publish()}
      okText={allPublished ? '关联生效版本' : '确认发布'}
      okButtonProps={{ disabled: !ready || !checked }}
      confirmLoading={busy}
      footer={(_, { CancelBtn, OkBtn }) => (
        <div className="feedback-publication-footer">
          {/* 正文滚动时，核对项仍与发布入口一起留在底栏。 */}
          {preparation.isSuccess && (
            <Checkbox checked={checked} onChange={(event) => setChecked(event.target.checked)}>
              已核对受影响内容和原问题的覆盖范围
            </Checkbox>
          )}
          <div className="feedback-publication-actions">
            <CancelBtn />
            <OkBtn />
          </div>
        </div>
      )}
    >
      <ReadState
        loading={preparation.isPending}
        error={preparation.error}
        retry={preparation.refetch}
      >
        {/* 反馈标识只显示一次，每份文档都有自己的章节、状态和检查入口。 */}
        <div className="feedback-publication-context">
          <span>关联反馈</span>
          <span>事项 #{detail.issue.id}</span>
        </div>
        <ul className="feedback-publication-scope" aria-label="发布文档">
          {rows.map((row) => (
            <li key={row.documentId}>
              <div className="feedback-publication-document">
                <strong title={row.revisionId ? '确认修订 ' + row.revisionId : undefined}>
                  {row.title}
                </strong>
                <Status
                  value={row.task?.status ?? 'PREPARED'}
                  label={row.task ? releaseStates[row.task.status] : '待准备'}
                />
              </div>
              <div className="feedback-publication-chapters">
                <span>
                  {pending
                    .filter((item) => item.documentId === row.documentId)
                    .map((item) => item.sectionTitle)
                    .join('、')}
                </span>
                <Link
                  target="_blank"
                  rel="noreferrer"
                  to={
                    row.task
                      ? '/releases/' + row.task.id + '?source=' + source
                      : '/releases?' +
                        queryString({ source, prepare: 1, prepareDocument: row.documentId })
                  }
                >
                  {row.task ? '核对构建与验证' : '准备发布'}
                </Link>
              </div>
            </li>
          ))}
        </ul>
        {error && (
          <Alert className="feedback-publication-error" type="error" showIcon title={error} />
        )}
      </ReadState>
    </Modal>
  );
}
