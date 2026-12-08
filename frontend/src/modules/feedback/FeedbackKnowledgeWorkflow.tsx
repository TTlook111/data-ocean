import { Alert, App, Button, Checkbox, Form, Input, Modal, Select, Space, Steps } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useContext, useDeferredValue, useRef, useState } from 'react';
import { Link } from 'react-router';
import { api, ApiError, mutation, queryString } from '../../shared/api';
import { ReadState, readErrorMessage } from '../../shared/Records';
import { SessionContext } from '../../shared/session';
import type { Page } from '../iam/types';
import type {
  FactOption,
  KnowledgeDocument,
  KnowledgeFact,
  KnowledgeRow,
} from '../knowledge/types';
import type { IssueDetail } from './types';
import { useFeedbackCommand } from './useFeedbackCommand';

/**
 * 环节和办理权限均取服务端回读，不在界面推断资格。
 */
export type KnowledgeWorkflow = {
  /** 已确认的路线和来源范围版本。 */
  route: 'GOVERNANCE' | 'KNOWLEDGE';
  scopeVersion: number;
  /** 当前环节以及可办理的职责。 */
  currentStep: StepCode | 'DONE';
  canWork: boolean;
  canAssign: boolean;
  canReview: boolean;
  /** 授权可见的治理对象与章节定位。 */
  fact?: KnowledgeFact['target'] | null;
  factRevisionId?: string | null;
  documentId?: string | null;
  chapterIndex?: number | null;
  /** 依实际顺序展示提前分派或默认办理人。 */
  steps: { code: StepCode; handlerId: string; handlerName: string; delegated: boolean }[];
  /** 当期补充核查，包括该账号可提交的结论入口。 */
  checks: {
    id: number;
    handlerName: string;
    requiredStep: StepCode | null;
    scope?: string;
    state: string;
    result?: string;
    canSubmit: boolean;
  }[];
};

/** 与后端知识主线共用的显示顺序。 */
type StepCode = 'GOVERNANCE' | 'DOCUMENT' | 'RELEASE' | 'VERIFY' | 'CLOSE';

/** 弹窗提交只带当前操作需要的对象。 */
type Fields = {
  route?: 'GOVERNANCE' | 'KNOWLEDGE' | 'UNLOCATED';
  rootCause?: string;
  basis?: string;
  factKey?: string;
  documentId?: string;
  chapterIndex?: number;
  step?: StepCode;
  handlerId?: string;
  scope?: string;
  requiredStep?: StepCode;
  reason?: string;
  carryCheckIds?: number[];
};

/** 仅回读知识生成当次返回的真实单节建议。 */
type ChapterSuggestion = {
  state: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED';
  changes: { proposed: { title: string; body: string } }[];
};

/** 章节核对绑定原文版本与用户实际看到的治理版本。 */
type ChapterBasis = {
  /** 已核对的正文和可提交的依据指纹。 */
  documentRevisionId: string;
  fingerprint: string | null;
  /** 引用新增、更新或移除时展示实际版本。 */
  changes: {
    target: KnowledgeFact['target'];
    label: string;
    previousRevisionId: string | null;
    currentRevisionId: string | null;
  }[];
  /** 无法采用的具体治理条目与原因。 */
  blocker: { target: KnowledgeFact['target']; label: string; reason: string } | null;
};

/** 页面上的阶段名沿用已评审原型。 */
const stepLabels: Record<StepCode, string> = {
  GOVERNANCE: '修正治理',
  DOCUMENT: '更新知识章节',
  RELEASE: '发布生效',
  VERIFY: '原问复验',
  CLOSE: '结案回告',
};

/**
 * 反馈办理区在原事项中展示阶段、分派和同源章节对照。
 */
export function FeedbackKnowledgeWorkflow({
  detail,
  workflow,
  refresh,
}: {
  /** 反馈归属、当前版本和已有核查事实。 */
  detail: IssueDetail;
  /** 现有事项尚未选定知识办理对象时为空。 */
  workflow?: KnowledgeWorkflow | null;
  /** 变更后刷新详情及列表待办。 */
  refresh: () => Promise<unknown>;
}) {
  const [mode, setMode] = useState<
    'review' | 'assign' | 'impact' | 'chapter' | 'check' | 'check-result'
  >();
  const [checkId, setCheckId] = useState<number>();
  const [keyword, setKeyword] = useState('');
  const [person, setPerson] = useState('');
  const [body, setBody] = useState<string>();
  const [task, setTask] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [checkedFingerprint, setCheckedFingerprint] = useState<string>();
  const [basisOnly, setBasisOnly] = useState(false);
  const [form] = Form.useForm<Fields>();
  const route = Form.useWatch('route', form);
  const selectedDocument = Form.useWatch('documentId', form);
  const selectedChapter = Form.useWatch('chapterIndex', form);
  const search = useDeferredValue(keyword);
  const handlerSearch = useDeferredValue(person);
  const { message, modal } = App.useApp();
  const session = useContext(SessionContext);
  const canGenerate = Boolean(session?.permissionCodes.includes('knowledge.generate'));
  const canOpenGovernance = Boolean(session?.permissionCodes.includes('governance.view'));
  const command = useFeedbackCommand(refresh);
  const generationCommand = useRef<string | undefined>(undefined);
  const base = '/feedback/issues/' + detail.issue.id + '/knowledge-workflow';
  const sourcePath = '/knowledge/sources/' + detail.issue.sourceId;
  const originRevision = detail.question?.evidence?.revisionId;

  // 选择器只查询反馈所在数据源，治理候选具有独立的确认状态。
  const facts = useQuery({
    queryKey: ['feedback-knowledge-facts', detail.issue.sourceId],
    queryFn: () => api<Page<FactOption>>(sourcePath + '/facts?pageSize=100'),
    enabled: mode === 'review' && route === 'GOVERNANCE',
    retry: false,
  });
  const documents = useQuery({
    queryKey: ['feedback-knowledge-documents', detail.issue.sourceId, mode, workflow?.fact, search],
    queryFn: () =>
      api<Page<KnowledgeRow>>(
        sourcePath +
          (mode === 'impact' && workflow?.fact
            ? '/affected-documents?' +
              queryString({ ...workflow.fact, keyword: search, pageSize: 30 })
            : '/documents?' + queryString({ keyword: search, pageSize: 30 })),
      ),
    enabled: (mode === 'review' && route === 'KNOWLEDGE') || mode === 'impact',
    retry: false,
  });
  const originDocument = useQuery({
    queryKey: ['feedback-origin-document', detail.issue.sourceId, originRevision],
    queryFn: () =>
      api<KnowledgeRow | null>(
        sourcePath + '/documents/from-revision?' + queryString({ revisionId: originRevision }),
      ),
    enabled: Boolean(originRevision) && mode === 'review' && route === 'KNOWLEDGE' && !search,
    retry: false,
  });
  const candidate = useQuery({
    queryKey: ['feedback-knowledge-document', detail.issue.sourceId, selectedDocument],
    queryFn: () => api<KnowledgeDocument>(sourcePath + '/documents/' + selectedDocument),
    enabled: Boolean(selectedDocument) && (mode === 'review' || mode === 'impact'),
    retry: false,
  });
  const chapter = useQuery({
    queryKey: ['feedback-knowledge-workflow-document', detail.issue.id, workflow?.scopeVersion],
    queryFn: () => api<KnowledgeDocument>(base + '/document'),
    enabled: Boolean(workflow?.documentId) && mode === 'chapter',
    retry: false,
  });
  const basisDocument = mode === 'chapter' ? workflow?.documentId : selectedDocument;
  const basisIndex = mode === 'chapter' ? workflow?.chapterIndex : selectedChapter;
  const hasBasisTarget =
    (mode === 'impact' || mode === 'chapter') && Boolean(basisDocument) && basisIndex != null;
  const basis = useQuery({
    queryKey: [
      'feedback-chapter-basis',
      detail.issue.id,
      workflow?.scopeVersion,
      mode,
      basisDocument,
      basisIndex,
    ],
    queryFn: () =>
      api<ChapterBasis>(
        base +
          '/chapter-basis?' +
          queryString({ documentId: basisDocument, chapterIndex: basisIndex }),
      ),
    enabled: hasBasisTarget,
    retry: false,
    refetchOnMount: 'always',
  });
  const suggestions = useQuery({
    queryKey: ['feedback-knowledge-suggestion', detail.issue.id, task],
    queryFn: () => api<ChapterSuggestion>(base + '/suggestions/' + task),
    enabled: Boolean(task) && mode === 'chapter',
    refetchInterval: ({ state }) => {
      // 任务形成结果或发生错误后停止自动回读。
      return !state.error && state.data?.state !== 'SUCCEEDED' && state.data?.state !== 'FAILED'
        ? 1100
        : false;
    },
    retry: false,
  });
  const handlers = useQuery({
    queryKey: ['feedback-knowledge-handlers', handlerSearch],
    queryFn: () =>
      api<Page<{ id: string; displayName: string }>>(
        '/feedback/assignees?' + queryString({ keyword: handlerSearch, pageSize: 30 }),
      ),
    enabled: mode === 'assign' || mode === 'check',
    retry: false,
  });
  const candidates = (facts.data?.items ?? []).flatMap(({ fact }) => (fact ? [fact] : []));
  const preferred = originDocument.data;
  const documentOptions = preferred
    ? [preferred, ...(documents.data?.items ?? []).filter(({ id }) => id !== preferred.id)]
    : (documents.data?.items ?? []);
  const chapterOptions = candidate.data?.content.sections.flatMap((section, value) => {
    // 治理后的章节选择只接受实际引用当前对象的章节。
    if (
      mode === 'impact' &&
      workflow?.fact &&
      !candidate.data?.references.some(
        (ref) =>
          ref.sectionIndex === value &&
          ref.target.objectId === workflow.fact?.objectId &&
          ref.target.targetId === workflow.fact?.targetId &&
          ref.target.kind === workflow.fact?.kind,
      )
    )
      return [];
    return [{ value, label: section.title }];
  });
  const original = chapter.data?.content.sections[workflow?.chapterIndex ?? -1];
  const proposed = suggestions.data?.changes[0]?.proposed.body;
  const draft = body ?? proposed ?? original?.body ?? '';
  const readyBasis =
    basis.isSuccess && !basis.isFetching && Boolean(basis.data.fingerprint) && !basis.data.blocker;
  const sameDocument = basis.data?.documentRevisionId === chapter.data?.revisionId;
  const changedBasis = Boolean(basis.data?.changes.length);
  const checked = Boolean(checkedFingerprint && checkedFingerprint === basis.data?.fingerprint);
  const canSaveChapter =
    readyBasis &&
    sameDocument &&
    checked &&
    (basisOnly ? changedBasis : Boolean(draft.trim()) && draft.trim() !== original?.body.trim());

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
    if (!hasBasisTarget) return null;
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
   * 按照打开场景恢复当前核查或显式安排的办理人。
   */
  function open(next: NonNullable<typeof mode>) {
    command.reset();
    setError('');
    setKeyword('');
    setPerson('');
    setBody(undefined);
    setTask(undefined);
    setCheckedFingerprint(undefined);
    setBasisOnly(false);
    generationCommand.current = undefined;
    form.resetFields();
    if (next === 'review') {
      form.setFieldsValue({
        route: workflow?.route ?? 'UNLOCATED',
        rootCause: detail.latestReview?.rootCause ?? undefined,
        basis: detail.latestReview?.note ?? undefined,
        documentId: workflow?.documentId ?? undefined,
        chapterIndex: workflow?.chapterIndex ?? undefined,
        factKey: workflow?.factRevisionId ?? undefined,
        carryCheckIds: workflow?.checks.map((entry) => entry.id) ?? [],
      });
    }
    if (next === 'assign' && workflow) {
      form.setFieldValue('step', workflow.currentStep);
    }
    setMode(next);
  }

  /**
   * 对已确认归因的对象变更，先向办理人明确旧阶段的处理后果。
   */
  function submit(values: Fields) {
    const fact = candidates.find((entry) => entry.revisionId === values.factKey);
    const changed =
      workflow &&
      mode === 'review' &&
      (values.route !== workflow.route ||
        (values.route === 'GOVERNANCE'
          ? fact?.target.targetId !== workflow.fact?.targetId
          : values.documentId !== workflow.documentId ||
            values.chapterIndex !== workflow.chapterIndex));
    if (changed) {
      modal.confirm({
        title: '确认归因变更',
        content: (
          <>
            <p>受影响的环节分派将撤回，原办理记录保留在事项历史。</p>
            <ul>
              {workflow.steps
                .slice(Math.max(0, index))
                .filter((item) => item.delegated)
                .map((item) => (
                  <li key={item.code}>
                    {stepLabels[item.code]} · {item.handlerName}
                  </li>
                ))}
            </ul>
          </>
        ),
        onOk: () => save(values),
      });
      return;
    }
    void save(values);
  }

  /**
   * 核查、分派和完成环节共用原命令回执及返回刷新。
   */
  async function save(values: Fields) {
    setBusy(true);
    setError('');
    try {
      if (mode === 'review') {
        const fact = candidates.find((entry) => entry.revisionId === values.factKey);
        await command.send(
          base + '/reviews',
          {
            route: values.route,
            review: {
              expectedVersion: detail.version,
              basis: values.basis,
              rootCause: values.rootCause,
            },
            fact: fact?.target,
            factRevisionId: fact?.revisionId,
            documentId: values.documentId,
            documentRevisionId: candidate.data?.revisionId,
            chapterIndex: values.chapterIndex,
            carryCheckIds: values.carryCheckIds,
          },
          'feedback.process',
        );
      } else if (mode === 'assign') {
        await command.send(
          base + '/assignments',
          { expectedVersion: detail.version, step: values.step, handlerId: values.handlerId },
          'feedback.assign',
        );
      } else if (mode === 'check') {
        await command.send(
          base + '/checks',
          {
            expectedVersion: detail.version,
            handlerId: values.handlerId,
            requiredStep: values.requiredStep,
            scope: values.scope,
          },
          'feedback.process',
        );
      } else if (mode === 'check-result') {
        await command.send(
          base + '/checks/' + checkId + '/results',
          { expectedVersion: detail.version, reason: values.reason },
          'feedback.process',
        );
      } else {
        await command.send(
          base + '/advancements',
          {
            expectedVersion: detail.version,
            documentId: values.documentId,
            chapterIndex: values.chapterIndex,
          },
          'feedback.process',
        );
      }
      await refresh();
      setMode(undefined);
      void message.success('已保存');
    } catch (failure) {
      setError(failure instanceof Error ? readErrorMessage(failure) : '办理请求失败');
      if (mode === 'impact' && failure instanceof ApiError) {
        // 重新核对提交期间变化的依赖，保留用户已选章节。
        void basis.refetch();
      }
    } finally {
      setBusy(false);
    }
  }

  /**
   * 生成在后台完成，网络不明时继续核对原命令。
   */
  async function generate() {
    if (!chapter.data || !workflow || !readyBasis || !sameDocument || basisOnly) return;
    setBusy(true);
    setError('');
    generationCommand.current ??= crypto.randomUUID();
    try {
      const receipt = await mutation(
        base +
          '/suggestions?' +
          queryString({
            scopeVersion: String(workflow.scopeVersion),
            revision: chapter.data.revisionId,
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
    if (!workflow || !chapter.data || !canSaveChapter) return;
    setBusy(true);
    setError('');
    try {
      await command.send(
        base +
          (!basisOnly && task && proposed
            ? '/suggestions/' + task + '/adoptions'
            : '/chapter-drafts'),
        {
          scopeVersion: workflow.scopeVersion,
          documentRevisionId: chapter.data.revisionId,
          ...(basisOnly ? { basisFingerprint: checkedFingerprint } : { body: draft }),
        },
        'knowledge.edit',
      );
      await refresh();
      setMode(undefined);
      void message.success('已保存章节草稿');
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

  const index = workflow?.steps.findIndex((item) => item.code === workflow.currentStep) ?? -1;
  const step = workflow?.currentStep;
  const stageActions =
    workflow?.canWork &&
    (step === 'GOVERNANCE' ? (
      <Space wrap>
        <Link to={'/governance/' + workflow.fact?.objectId + '?source=' + detail.issue.sourceId}>
          打开治理条目
        </Link>
        <Button onClick={() => open('impact')}>核对受影响文档</Button>
      </Space>
    ) : step === 'DOCUMENT' ? (
      <Space wrap>
        <Button type="primary" onClick={() => open('chapter')}>
          修订知识章节
        </Button>
        <Link to={'/knowledge/' + workflow.documentId + '?source=' + detail.issue.sourceId}>
          核对并确认文档
        </Link>
        <Button loading={busy} onClick={() => void save({})}>
          进入发布
        </Button>
      </Space>
    ) : step === 'RELEASE' ? (
      <Link to={'/releases?source=' + detail.issue.sourceId}>发布与版本</Link>
    ) : null);
  return (
    <>
      {/* 核查动作靠近核查结论，阶段与负责人各自回看。 */}
      {(workflow?.canReview ?? detail.canReview) && !detail.evidenceRestricted && (
        <Button type="link" onClick={() => open('review')}>
          {workflow ? '更新核查结论' : '确认归因和对象'}
        </Button>
      )}
      {workflow && (
        <section className="feedback-workflow" aria-label="当前反馈办理流程">
          <div>
            <h3>{step === 'DONE' ? '已办结' : step && stepLabels[step]}</h3>
            {stageActions}
            {workflow.canAssign && index >= 0 && step !== 'CLOSE' && (
              <Button onClick={() => open('assign')}>分派环节</Button>
            )}
            {workflow.canReview && step !== 'DONE' && (
              <Button onClick={() => open('check')}>新增补充核查</Button>
            )}
            {!mode && error && <Alert type="error" showIcon title={error} />}
          </div>
          {/* 办理进度保持反馈主线，明确各阶段办理人。 */}
          <aside aria-label="办理进度">
            <h3>办理进度</h3>
            <Steps
              size="small"
              orientation="vertical"
              current={step === 'DONE' ? workflow.steps.length : index}
              items={workflow.steps.map((item) => ({
                title: stepLabels[item.code],
                content: item.handlerName ?? undefined,
              }))}
            />
          </aside>
        </section>
      )}
      {/* 补充核查展示范围及实际结论，必要时按指定阶段等待。 */}
      {Boolean(workflow?.checks.length) && (
        <section className="feedback-work-section" aria-label="补充核查">
          <h3>补充核查</h3>
          <ul className="feedback-entries">
            {workflow?.checks.map((entry) => (
              <li key={entry.id}>
                <strong>{entry.scope ?? '核查范围受限'}</strong>
                <p>
                  {entry.handlerName} ·{' '}
                  {entry.requiredStep ? stepLabels[entry.requiredStep] + '前核齐' : '仅作参考'}
                </p>
                {entry.result && <p className="feedback-text">{entry.result}</p>}
                {entry.canSubmit && (
                  <Button
                    onClick={() => {
                      setCheckId(entry.id);
                      open('check-result');
                    }}
                  >
                    提交核查结论
                  </Button>
                )}
              </li>
            ))}
          </ul>
        </section>
      )}
      {mode && (
        <Modal
          open
          width={mode === 'chapter' ? 848 : 600}
          title={
            mode === 'review'
              ? '核查并确认归因'
              : mode === 'assign'
                ? '分派环节'
                : mode === 'impact'
                  ? '核对受影响文档'
                  : mode === 'check'
                    ? '新增补充核查'
                    : mode === 'check-result'
                      ? '提交核查结论'
                      : '修订知识章节'
          }
          onCancel={() => setMode(undefined)}
          maskClosable={false}
          confirmLoading={busy}
          okText={mode === 'chapter' ? (basisOnly ? '确认更新依据' : '确认章节修订') : '确认'}
          okButtonProps={{
            disabled:
              (mode === 'chapter' && !canSaveChapter) ||
              (mode === 'impact' &&
                (!readyBasis || basis.data?.documentRevisionId !== candidate.data?.revisionId)),
          }}
          onOk={() => (mode === 'chapter' ? void saveChapter() : form.submit())}
        >
          {error && <Alert type="error" showIcon title={error} />}
          {mode === 'chapter' ? (
            <ReadState loading={chapter.isPending} error={chapter.error} retry={chapter.refetch}>
              {original && (
                <div className="feedback-chapter">
                  <p>
                    {chapter.data?.content.title} · {original.title}
                  </p>
                  {/* 依据更新与正文改写共享对照，仅展示该动作需要的编辑入口。 */}
                  {basisNotice()}
                  {readyBasis && sameDocument && changedBasis && (
                    <section aria-label="治理依据变更">
                      <h3>治理依据变更</h3>
                      <ul>
                        {basis.data?.changes.map(
                          ({ target, label, previousRevisionId, currentRevisionId }) => (
                            <li key={[target.objectId, target.kind, target.targetId].join(':')}>
                              {label} · {previousRevisionId ?? '新增'} →{' '}
                              {currentRevisionId ?? '移除'}
                            </li>
                          ),
                        )}
                      </ul>
                      <Checkbox
                        checked={basisOnly}
                        onChange={(event) => {
                          setBasisOnly(event.target.checked);
                          setCheckedFingerprint(undefined);
                        }}
                      >
                        只更新治理依据
                      </Checkbox>
                    </section>
                  )}
                  <div className={basisOnly ? undefined : 'feedback-chapter-comparison'}>
                    <section aria-label="当前正文">
                      <h3>当前正文</h3>
                      <p className="feedback-text">{original.body}</p>
                    </section>
                    {!basisOnly && (
                      <section aria-label="修订正文">
                        <label htmlFor="feedback-revised-chapter">修订正文</label>
                        <Input.TextArea
                          id="feedback-revised-chapter"
                          rows={6}
                          value={draft}
                          onChange={(event) => {
                            setBody(event.target.value);
                            setCheckedFingerprint(undefined);
                          }}
                        />
                      </section>
                    )}
                  </div>
                  {!basisOnly && (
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
                  <Checkbox
                    checked={checked}
                    disabled={!readyBasis || !sameDocument}
                    onChange={(event) => {
                      setCheckedFingerprint(
                        event.target.checked ? (basis.data?.fingerprint ?? undefined) : undefined,
                      );
                    }}
                  >
                    {basisOnly ? '已核对新的治理依据' : '已核对修订正文与治理依据'}
                  </Checkbox>
                </div>
              )}
            </ReadState>
          ) : (
            <Form form={form} layout="vertical" onFinish={submit}>
              {mode === 'review' && (
                <>
                  <Form.Item name="route" label="问题归因" rules={[{ required: true }]}>
                    <Select
                      options={[
                        { value: 'UNLOCATED', label: '尚未定位' },
                        { value: 'GOVERNANCE', label: '治理定义缺失或有误' },
                        { value: 'KNOWLEDGE', label: '治理已明确，知识文档需要修改' },
                      ]}
                    />
                  </Form.Item>
                  {route === 'GOVERNANCE' && (
                    <Form.Item name="factKey" label="治理对象" rules={[{ required: true }]}>
                      <Select
                        showSearch
                        optionFilterProp="label"
                        loading={facts.isPending}
                        options={candidates.map((fact) => ({
                          value: fact.revisionId,
                          label: fact.label,
                        }))}
                      />
                    </Form.Item>
                  )}
                </>
              )}
              {((mode === 'review' && route === 'KNOWLEDGE') || mode === 'impact') && (
                <>
                  <Form.Item name="documentId" label="同源知识文档" rules={[{ required: true }]}>
                    <Select
                      showSearch
                      filterOption={false}
                      onSearch={setKeyword}
                      onChange={() => form.setFieldValue('chapterIndex', undefined)}
                      loading={documents.isPending}
                      options={documentOptions.map(({ id, title }) => ({
                        value: id,
                        label: id === preferred?.id ? title + '（原问引用）' : title,
                      }))}
                    />
                  </Form.Item>
                  <Form.Item name="chapterIndex" label="修订章节" rules={[{ required: true }]}>
                    <Select loading={candidate.isFetching} options={chapterOptions} />
                  </Form.Item>
                  {mode === 'impact' && basisNotice()}
                </>
              )}
              {mode === 'review' && (
                <>
                  <Form.Item name="rootCause" label="核实根因">
                    <Input.TextArea rows={2} maxLength={500} />
                  </Form.Item>
                  <Form.Item
                    name="basis"
                    label="核查依据"
                    rules={[{ required: true, whitespace: true }]}
                  >
                    <Input.TextArea rows={3} maxLength={1000} />
                  </Form.Item>
                  {Boolean(workflow?.checks.length) && (
                    <Form.Item name="carryCheckIds" label="变更后保留的核查">
                      <Checkbox.Group
                        options={workflow?.checks.map((entry) => ({
                          value: entry.id,
                          label: entry.scope ?? '补充核查',
                        }))}
                      />
                    </Form.Item>
                  )}
                </>
              )}
              {mode === 'assign' && (
                <>
                  <Form.Item name="step" label="办理环节" rules={[{ required: true }]}>
                    <Select
                      options={workflow?.steps
                        .slice(index)
                        .filter((item) => item.code !== 'CLOSE')
                        .map((item) => ({ value: item.code, label: stepLabels[item.code] }))}
                    />
                  </Form.Item>
                  <Form.Item name="handlerId" label="办理人" rules={[{ required: true }]}>
                    <Select
                      showSearch
                      filterOption={false}
                      onSearch={setPerson}
                      loading={handlers.isPending}
                      options={handlers.data?.items.map(({ id, displayName }) => ({
                        value: id,
                        label: displayName,
                      }))}
                    />
                  </Form.Item>
                </>
              )}
              {mode === 'check' && (
                <>
                  <Form.Item name="handlerId" label="核查办理人" rules={[{ required: true }]}>
                    <Select
                      showSearch
                      filterOption={false}
                      onSearch={setPerson}
                      loading={handlers.isPending}
                      options={handlers.data?.items.map(({ id, displayName }) => ({
                        value: id,
                        label: displayName,
                      }))}
                    />
                  </Form.Item>
                  <Form.Item name="requiredStep" label="结果用途">
                    <Select
                      allowClear
                      placeholder="仅作参考"
                      options={workflow?.steps.slice(Math.max(0, index)).map((item) => ({
                        value: item.code,
                        label: stepLabels[item.code] + '前核齐',
                      }))}
                    />
                  </Form.Item>
                  <Form.Item
                    name="scope"
                    label="核查范围"
                    rules={[{ required: true, whitespace: true }]}
                  >
                    <Input.TextArea rows={3} maxLength={600} />
                  </Form.Item>
                </>
              )}
              {mode === 'check-result' && (
                <Form.Item
                  name="reason"
                  label="核查结论和依据"
                  rules={[{ required: true, whitespace: true }]}
                >
                  <Input.TextArea rows={4} maxLength={1000} />
                </Form.Item>
              )}
            </Form>
          )}
        </Modal>
      )}
    </>
  );
}
