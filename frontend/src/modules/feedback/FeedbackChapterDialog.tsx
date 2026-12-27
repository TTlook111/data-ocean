import { Alert, Button, Checkbox, Input, Modal, Space } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useContext, useRef, useState } from 'react';
import { Link } from 'react-router';
import { useAppFeedback } from '../../shared/controlAccessibility';
import { api, ApiError, mutation, queryString } from '../../shared/api';
import { pollingRead } from '../../shared/polling';
import { ReadState, readErrorMessage } from '../../shared/Records';
import { SessionContext } from '../../shared/session';
import type { KnowledgeDocument, KnowledgeFact } from '../knowledge/types';
import type { FeedbackChapter, IssueDetail } from './types';
import { useFeedbackCommand } from './useFeedbackCommand';

/** 仅回读知识生成当次返回的真实单节建议。 */
type ChapterSuggestion = {
  /** 章节建议任务的当前状态。 */
  state: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED';
  /** 本轮生成的候选章节内容。 */
  changes: {
    /** 建议采纳后的章节。 */
    proposed: {
      /** 建议的章节标题。 */
      title: string;
      /** 建议替换的正文。 */
      body: string;
    };
  }[];
};

/** 章节核对绑定原文版本与用户实际看到的治理版本。 */
type ChapterBasis = {
  /** 已核对的正文和可提交的依据指纹。 */
  documentRevisionId: string;
  /** 当前章节依据的指纹，用于识别生成后的变化。 */
  fingerprint: string | null;
  /** 引用新增、更新或移除时展示实际版本。 */
  changes: {
    /** 需要同步的治理目标。 */
    target: KnowledgeFact['target'];
    /** 办理人可见的治理对象名称。 */
    label: string;
    /** 章节原来使用的治理修订。 */
    previousRevisionId: string | null;
    /** 本次准备引用的最新修订。 */
    currentRevisionId: string | null;
  }[];
  /** 无法采用的具体治理条目与原因。 */
  blocker: {
    /** 尚不能用作章节依据的治理对象。 */
    target: KnowledgeFact['target'];
    /** 当前可展示的目标名称。 */
    label: string;
    /** 阻止继续生成或采纳的原因。 */
    reason: string;
  } | null;
};

/**
 * 从一个确切章节读取正文和治理依据，在同一对照窗口办理生成、修订和确认。
 */
export function FeedbackChapterDialog({
  detail,
  target,
  scopeVersion,
  initialBasisOnly,
  close,
  refresh,
}: {
  /** 办理事项及当前并发版本。 */
  detail: IssueDetail;
  /** 本次核对固定的受影响章节。 */
  target: FeedbackChapter;
  /** 归因确认时保存的办理范围版本。 */
  scopeVersion: number;
  /** 从依据更新入口打开时默认保留正文。 */
  initialBasisOnly: boolean;
  /** 回到原事项或受影响章节清单。 */
  close: () => void;
  /** 更新事项详情及本人的办理状态。 */
  refresh: () => Promise<unknown>;
}) {
  const [savedDraft, setSavedDraft] = useState<number>();
  const [body, setBody] = useState<string>();
  const [manualEdit, setManualEdit] = useState(false);
  const [task, setTask] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [checkedFingerprint, setCheckedFingerprint] = useState<string>();
  const [basisOnly, setBasisOnly] = useState(initialBasisOnly);
  const { message } = useAppFeedback();
  const session = useContext(SessionContext);
  const canGenerate = Boolean(session?.permissionCodes.includes('knowledge.generate'));
  const canOpenGovernance = Boolean(session?.permissionCodes.includes('governance.view'));
  const command = useFeedbackCommand(refresh);
  const generationCommand = useRef<string | undefined>(undefined);
  const { documentId: chapterDocument, chapterIndex } = target;
  const base = '/feedback/issues/' + detail.issue.id + '/knowledge-workflow';
  const chapterAddress = { documentId: chapterDocument, chapterIndex };
  const chapterPath = base + '/document?' + queryString(chapterAddress);

  const chapter = useQuery({
    queryKey: ['feedback-knowledge-workflow-document', detail.issue.id, scopeVersion, chapterPath],
    queryFn: () => api<KnowledgeDocument>(chapterPath),
    retry: false,
  });
  const basisDocument = chapterDocument;
  const basisIndex = chapterIndex;
  const basis = useQuery({
    queryKey: [
      'feedback-chapter-basis',
      detail.issue.id,
      scopeVersion,
      'chapter',
      basisDocument,
      basisIndex,
    ],
    queryFn: () =>
      api<ChapterBasis>(
        base +
          '/chapter-basis?' +
          queryString({ documentId: basisDocument, chapterIndex: basisIndex }),
      ),
    retry: false,
    refetchOnMount: 'always',
  });
  const suggestions = useQuery({
    queryKey: ['feedback-knowledge-suggestion', detail.issue.id, task],
    queryFn: pollingRead<ChapterSuggestion>(base + '/suggestions/' + task),
    enabled: Boolean(task),
    refetchInterval: ({ state }) => {
      // 任务形成结果或发生错误后停止自动回读。
      return !state.error && state.data?.state !== 'SUCCEEDED' && state.data?.state !== 'FAILED'
        ? 1100
        : false;
    },
    retry: false,
  });
  const original = chapter.data?.content.sections[chapterIndex];
  const proposed = suggestions.data?.changes[0]?.proposed.body;
  const draft = body ?? proposed ?? original?.body ?? '';
  const editVisible = manualEdit || proposed !== undefined;
  const readyBasis =
    basis.isSuccess && !basis.isFetching && Boolean(basis.data.fingerprint) && !basis.data.blocker;
  const sameDocument = basis.data?.documentRevisionId === chapter.data?.revisionId;
  const basisChanges = basis.data?.changes ?? [];
  const changedBasis = basisChanges.length > 0;
  const checked = Boolean(checkedFingerprint && checkedFingerprint === basis.data?.fingerprint);
  const canSaveChapter =
    savedDraft ||
    (readyBasis &&
      sameDocument &&
      checked &&
      (basisOnly ? changedBasis : Boolean(draft.trim()) && draft.trim() !== original?.body.trim()));

  /**
   * 指向同源治理详情，保留待办弹窗中的目标章节。
   */
  function governanceLink(target: KnowledgeFact['target']) {
    const section =
      target.kind === 'METRIC' ? 'metrics' : target.kind === 'RELATION' ? 'relations' : undefined;
    return (
      '/governance/' +
      target.objectId +
      '?' +
      queryString({
        source: detail.issue.sourceId,
        entry: target.kind === 'COLUMN' ? target.targetId : 'table',
        section,
        candidate: section ? target.targetId : undefined,
      })
    );
  }

  /**
   * 当前步骤先说明待办条目，并允许刷新正式确认的结果。
   */
  function basisNotice() {
    if (basis.isFetching) return <div role="status">正在核对治理依据…</div>;
    const retry = <Button onClick={() => void basis.refetch()}>重新核对</Button>;
    if (basis.isError) {
      return <Alert type="error" showIcon title={readErrorMessage(basis.error)} action={retry} />;
    }
    const blocked = basis.data?.blocker;
    if (!blocked) return null;
    return (
      <Alert
        type="warning"
        showIcon
        title={blocked.label + '需先核对'}
        description={
          <Space direction="vertical">
            <span>{blocked.reason}</span>
            {canOpenGovernance && (
              <Link to={governanceLink(blocked.target)} target="_blank" rel="noreferrer">
                打开治理条目
              </Link>
            )}
          </Space>
        }
        action={retry}
      />
    );
  }

  /**
   * 生成在后台完成，网络不明时继续核对原命令。
   */
  async function generate() {
    if (!chapter.data || !readyBasis || !sameDocument || basisOnly) return;
    setBusy(true);
    setError('');
    generationCommand.current ??= crypto.randomUUID();
    try {
      const receipt = await mutation(
        base +
          '/suggestions?' +
          queryString({
            scopeVersion: String(scopeVersion),
            revision: chapter.data.revisionId,
            ...chapterAddress,
          }),
        'POST',
        undefined,
        'knowledge.generate',
        generationCommand.current,
      );
      setTask(receipt.targetId);
      generationCommand.current = undefined;
      setCheckedFingerprint(undefined);
    } catch (failure) {
      setError(failure instanceof Error ? readErrorMessage(failure) : '生成请求失败');
    } finally {
      setBusy(false);
    }
  }

  /**
   * 人工确认后保存草稿，后续仍走文档审核与发布。
   */
  async function saveChapter() {
    if (!chapter.data || !canSaveChapter) return;
    setBusy(true);
    setError('');
    try {
      let savedVersion = savedDraft;
      if (!savedDraft) {
        await command.send(
          base +
            (!basisOnly && task && proposed
              ? '/suggestions/' + task + '/adoptions'
              : '/chapter-drafts'),
          {
            scopeVersion,
            documentRevisionId: chapter.data.revisionId,
            ...chapterAddress,
            ...(basisOnly ? { basisFingerprint: checkedFingerprint } : { body: draft }),
          },
          'knowledge.edit',
          (receipt) => {
            savedVersion = receipt.version;
            setSavedDraft(receipt.version);
          },
        );
      }
      const newest = await api<KnowledgeDocument>(chapterPath);
      if (savedVersion !== newest.document.version) {
        // 保存到读取之间若有他人改稿，必须由办理人重新打开并核对。
        throw new ApiError(409001, '文档已产生其他修订，请重新核对本章后确认');
      }
      await command.send(
        base + '/chapter-confirmations',
        {
          expectedVersion: detail.version,
          ...chapterAddress,
          revisionId: newest.revisionId,
        },
        'feedback.process',
      );
      await refresh();
      close();
      void message.success('已确认章节');
    } catch (failure) {
      setError(failure instanceof Error ? readErrorMessage(failure) : '章节保存失败');
      if (failure instanceof ApiError) {
        // 明确拒绝后更新对照，提交结果未知时保留原提案供同一命令核实。
        setCheckedFingerprint(undefined);
        void chapter.refetch();
        void basis.refetch();
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      centered
      rootClassName="feedback-dialog-root"
      width={basisOnly ? 640 : 848}
      className="feedback-reference-dialog feedback-chapter-dialog"
      title={basisOnly ? '核对章节依据' : '修订知识章节'}
      onCancel={close}
      mask={{ closable: false }}
      confirmLoading={busy}
      okText={basisOnly ? '确认更新依据' : '确认章节修订'}
      okButtonProps={{ disabled: !canSaveChapter }}
      onOk={() => void saveChapter()}
      footer={
        original
          ? (_, { CancelBtn, OkBtn }) => (
              <div className="feedback-chapter-footer">
                {(basisOnly || editVisible) && (
                  <Checkbox
                    checked={checked}
                    disabled={!readyBasis || !sameDocument}
                    onChange={(event) =>
                      setCheckedFingerprint(
                        event.target.checked ? (basis.data?.fingerprint ?? undefined) : undefined,
                      )
                    }
                  >
                    {basisOnly ? '已核对新的治理依据' : '已核对修订正文与治理依据'}
                  </Checkbox>
                )}
                <Space>
                  <CancelBtn />
                  {!basisOnly && !editVisible ? (
                    <>
                      <Button onClick={() => setManualEdit(true)}>手工修订</Button>
                      {canGenerate && (
                        <Button
                          type="primary"
                          disabled={!readyBasis || !sameDocument}
                          loading={
                            busy ||
                            suggestions.data?.state === 'QUEUED' ||
                            suggestions.data?.state === 'RUNNING'
                          }
                          onClick={() => void generate()}
                        >
                          生成更新建议
                        </Button>
                      )}
                    </>
                  ) : (
                    <OkBtn />
                  )}
                </Space>
              </div>
            )
          : undefined
      }
    >
      {error && <Alert type="error" showIcon title={error} />}
      <ReadState loading={chapter.isPending} error={chapter.error} retry={chapter.refetch}>
        {original && (
          <div className="feedback-chapter">
            <p className="feedback-chapter-object">
              {chapter.data?.content.title} · {original.title}
            </p>
            {/* 依据更新与正文改写共享对照，仅展示该动作需要的编辑入口。 */}
            {basisNotice()}
            {readyBasis && sameDocument && (
              <section className="feedback-chapter-basis" aria-label="治理依据">
                <h3>治理依据</h3>
                {changedBasis ? (
                  <ul className="feedback-basis-changes" aria-label="治理依据变更">
                    {/* 修订编号用于判断引用变化，页面只呈现条目和变化状态。 */}
                    {basisChanges.map(
                      ({ target, label, previousRevisionId, currentRevisionId }) => (
                        <li key={[target.objectId, target.kind, target.targetId].join(':')}>
                          <strong>{label}</strong>
                          <span>
                            {!currentRevisionId
                              ? '移除引用'
                              : previousRevisionId
                                ? '依据已更新'
                                : '新增引用'}
                          </span>
                        </li>
                      ),
                    )}
                  </ul>
                ) : (
                  <p>本次沿用当前治理依据。</p>
                )}
                {changedBasis && (
                  <Checkbox
                    checked={basisOnly}
                    onChange={(event) => {
                      setBasisOnly(event.target.checked);
                      setCheckedFingerprint(undefined);
                    }}
                  >
                    只更新治理依据
                  </Checkbox>
                )}
              </section>
            )}
            <div
              className={`feedback-chapter-comparison${basisOnly ? ' feedback-chapter-basis-only' : ''}`}
            >
              <section aria-label="当前正文">
                <h3>当前正文</h3>
                <p className="feedback-text">{original.body}</p>
              </section>
              {!basisOnly && (
                <section aria-label="修订正文">
                  <label htmlFor="feedback-revised-chapter">修订正文</label>
                  {editVisible ? (
                    <Input.TextArea
                      id="feedback-revised-chapter"
                      autoSize
                      value={draft}
                      onChange={(event) => {
                        setBody(event.target.value);
                        setCheckedFingerprint(undefined);
                      }}
                    />
                  ) : (
                    <p className="feedback-chapter-placeholder">生成建议或手工修订</p>
                  )}
                </section>
              )}
            </div>
            {!basisOnly && editVisible && (
              <Space wrap>
                {canGenerate && (
                  <Button
                    disabled={!readyBasis || !sameDocument}
                    loading={
                      busy ||
                      suggestions.data?.state === 'QUEUED' ||
                      suggestions.data?.state === 'RUNNING'
                    }
                    onClick={() => void generate()}
                  >
                    生成更新建议
                  </Button>
                )}
                {proposed && body !== undefined && (
                  <Button
                    type="link"
                    onClick={() => {
                      setBody(undefined);
                      setCheckedFingerprint(undefined);
                    }}
                  >
                    填入建议
                  </Button>
                )}
              </Space>
            )}
            {suggestions.data?.state === 'FAILED' && (
              <Alert type="warning" title="建议生成未完成，可继续手工修订" />
            )}
            {suggestions.isError && (
              <Alert type="warning" title={readErrorMessage(suggestions.error)} />
            )}
          </div>
        )}
      </ReadState>
    </Modal>
  );
}
