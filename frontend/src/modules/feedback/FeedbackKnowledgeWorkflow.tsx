import {
  Alert,
  App,
  Button,
  Checkbox,
  Form,
  Input,
  Modal,
  Pagination,
  Radio,
  Select,
  Space,
  Table,
  Tag,
} from 'antd';
import { useQuery } from '@tanstack/react-query';
import {
  useContext,
  useDeferredValue,
  useEffect,
  useRef,
  useState,
  type ReactNode,
  type RefObject,
} from 'react';
import { createPortal } from 'react-dom';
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
import type { ResolutionAction } from './FeedbackResolutionDialog';
import { useFeedbackCommand } from './useFeedbackCommand';
import { FeedbackPublication } from './FeedbackPublication';
import { FeedbackGovernanceDialog } from './FeedbackGovernanceDialog';
import { FeedbackWorkPanel, workState, type FeedbackTaskEntry } from './FeedbackWorkPanel';

/** 固定到本轮事项的受影响章节。 */
export type FeedbackChapter = {
  documentId: string;
  chapterIndex: number;
  title: string;
  sectionTitle: string;
  baselineRevisionId: string;
  confirmedRevisionId: string | null;
  bindingId: string | null;
};

/**
 * 环节和办理权限均取服务端回读，不在界面推断资格。
 */
export type KnowledgeWorkflow = {
  /** 已确认的路线和来源范围版本。 */
  route:
    | 'GOVERNANCE'
    | 'KNOWLEDGE'
    | 'EXISTING'
    | 'SOURCE_DATA'
    | 'TECHNICAL'
    | 'EXPECTED'
    | 'UNLOCATED';
  scopeVersion: number;
  /** 当前环节以及可办理的职责。 */
  currentStep: StepCode | 'DONE' | 'LOCATE';
  canWork: boolean;
  canAssign: boolean;
  canReview: boolean;
  /** 当前章节办理人可以调整待发布的确认。 */
  canReopenChapter?: boolean;
  /** 授权可见的治理对象与章节定位。 */
  fact?: KnowledgeFact['target'] | null;
  factRevisionId?: string | null;
  governanceRevised?: boolean;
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
    canCancel?: boolean;
    hasRemainingImpact?: boolean;
  }[];
  /** 治理路线的逐章工作清单。 */
  chapters?: FeedbackChapter[];
  /** 接手方和对应的交接记录。 */
  handoff?: { team: string; reference: string; accepted: boolean } | null;
  /** 移交已登记，仍在等待接手确认。 */
  handoffPending?: boolean;
};

/** 与后端知识主线共用的显示顺序。 */
type StepCode =
  | 'GOVERNANCE'
  | 'DOCUMENT'
  | 'RELEASE'
  | 'VERIFY'
  | 'CLOSE'
  | 'EXISTING'
  | 'HANDOFF'
  | 'EXTERNAL_WAIT'
  | 'EXTERNAL_VERIFY'
  | 'EXPLAIN';

/** 弹窗提交只带当前操作需要的对象。 */
type Fields = {
  route?: KnowledgeWorkflow['route'] | 'UNLOCATED';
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
  carryTaskIds?: number[];
  remainingImpactCovered?: boolean;
  team?: string;
  reference?: string;
  accepted?: boolean;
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

/** 推荐对象仍沿用同源选择器的稳定身份，并携带可向办理人展示的依据。 */
type GovernanceCandidate = KnowledgeFact & {
  basis: 'EXECUTED' | 'CITED' | 'ANSWER_MATCH' | 'SELECTED';
  matchedText: string | null;
  previousRevisionId: string | null;
};

/** 区分原执行和原回答可核对的引用，避免把文字匹配当成执行事实。 */
const candidateBasisLabels = {
  EXECUTED: '实际执行使用',
  CITED: '引用章节说明',
  ANSWER_MATCH: '原回答关键词匹配',
  SELECTED: '已确认的修改对象',
};

/** 页面上的阶段名沿用已评审原型。 */
const stepLabels: Record<StepCode, string> = {
  GOVERNANCE: '修正治理',
  DOCUMENT: '更新知识章节',
  RELEASE: '发布生效',
  VERIFY: '原问复验',
  CLOSE: '结案回告',
  EXISTING: '关联生效版本',
  HANDOFF: '跟进修复与生效',
  EXTERNAL_WAIT: '等待外部修复生效',
  EXTERNAL_VERIFY: '复验实际修复',
  EXPLAIN: '说明结案',
};

/** 与交互稿一致的初始归因入口，确认后仅展开适用的路线。 */
const routes: { value: NonNullable<Fields['route']>; label: string }[] = [
  { value: 'GOVERNANCE', label: '治理定义缺失或有误' },
  { value: 'KNOWLEDGE', label: '治理已明确，知识文档需要修改' },
  { value: 'EXISTING', label: '已有生效版本覆盖原问题' },
  { value: 'SOURCE_DATA', label: '源数据异常' },
  { value: 'TECHNICAL', label: '系统缺陷' },
  { value: 'EXPECTED', label: '已核实为预期行为' },
  { value: 'UNLOCATED', label: '尚未定位' },
];

/**
 * 反馈办理区在原事项中展示阶段、分派和同源章节对照。
 */
export function FeedbackKnowledgeWorkflow({
  detail,
  workflow,
  refresh,
  workspaceRoot,
  onAction,
  requestSupplement,
  primarySlot,
  addRepair,
  originalResponse,
  viewRecords,
  viewEvidence,
  repairTasks = [],
  taskId,
  onSelectTask = () => undefined,
  openMyTask = false,
  children,
}: {
  /** 反馈归属、当前版本和已有核查事实。 */
  detail: IssueDetail;
  /** 现有事项尚未选定知识办理对象时为空。 */
  workflow?: KnowledgeWorkflow | null;
  /** 变更后刷新详情及列表待办。 */
  refresh: () => Promise<unknown>;
  /** 事项详情为核查和影响清单提供独立的工作区域。 */
  workspaceRoot?: RefObject<HTMLElement | null>;
  /** 原问复验、实际修复及结案沿用正式表单。 */
  onAction?: (action: ResolutionAction) => void;
  /** 核查材料不足时沿用原提问人补充。 */
  requestSupplement?: () => void;
  /** 事项详情的固定底栏负责承载当前步骤主操作。 */
  primarySlot?: HTMLElement | null;
  /** 关联修复和反馈记录继续走已有详情入口。 */
  addRepair?: () => void;
  originalResponse?: ReactNode;
  viewRecords?: () => void;
  viewEvidence?: () => void;
  /** 关联任务与补充核查在同一表格内，切换后从固定底栏办理。 */
  repairTasks?: FeedbackTaskEntry[];
  taskId?: string;
  onSelectTask?: (id?: string) => void;
  openMyTask?: boolean;
  children?: ReactNode;
}) {
  const [mode, setMode] = useState<
    | 'review'
    | 'assign'
    | 'chapter'
    | 'check'
    | 'check-result'
    | 'check-cancel'
    | 'check-replace'
    | 'affected'
    | 'handoff'
  >();
  const [editingChapter, setEditingChapter] = useState<FeedbackChapter>();
  const [publishing, setPublishing] = useState(false);
  const [editingGovernance, setEditingGovernance] = useState(false);
  const [savedDraft, setSavedDraft] = useState<number>();
  const [checkId, setCheckId] = useState<number>();
  const [keyword, setKeyword] = useState('');
  const [factKeyword, setFactKeyword] = useState('');
  const [searchingFacts, setSearchingFacts] = useState(false);
  const [candidatePage, setCandidatePage] = useState(1);
  const [rememberedFact, setRememberedFact] = useState<KnowledgeFact>();
  const [choosingRoute, setChoosingRoute] = useState(true);
  const [person, setPerson] = useState('');
  const [body, setBody] = useState<string>();
  const [manualEdit, setManualEdit] = useState(false);
  const [task, setTask] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [checkedFingerprint, setCheckedFingerprint] = useState<string>();
  const [basisOnly, setBasisOnly] = useState(false);
  const [form] = Form.useForm<Fields>();
  const route = Form.useWatch('route', form);
  const selectedFact = Form.useWatch('factKey', form);
  const selectedDocument = Form.useWatch('documentId', form);
  const selectedChapter = Form.useWatch('chapterIndex', form);
  const chapterDocument = editingChapter?.documentId;
  const chapterIndex = editingChapter?.chapterIndex;
  const search = useDeferredValue(keyword.trim());
  const factSearch = useDeferredValue(factKeyword.trim());
  const handlerSearch = useDeferredValue(person);
  const { message, modal } = App.useApp();
  const session = useContext(SessionContext);
  const canGenerate = Boolean(session?.permissionCodes.includes('knowledge.generate'));
  const canOpenGovernance = Boolean(session?.permissionCodes.includes('governance.view'));
  const command = useFeedbackCommand(refresh);
  const generationCommand = useRef<string | undefined>(undefined);
  const base = '/feedback/issues/' + detail.issue.id + '/knowledge-workflow';
  const chapterAddress = editingChapter
    ? { documentId: editingChapter.documentId, chapterIndex: editingChapter.chapterIndex }
    : {};
  const chapterPath =
    base + '/document' + (editingChapter ? '?' + queryString(chapterAddress) : '');
  const sourcePath = '/knowledge/sources/' + detail.issue.sourceId;
  const originRevision = detail.question?.evidence?.revisionId;
  const choosingTarget = mode === 'review' && (route === 'GOVERNANCE' || route === 'KNOWLEDGE');
  const candidatePageSize = 10;
  const choosingFact = mode === 'review' && route === 'GOVERNANCE' && !choosingRoute;

  // 相关候选按事项读出，独立于同源目录检索的关键字和分页。
  const relatedFacts = useQuery({
    queryKey: ['feedback-governance-candidates', detail.issue.id, detail.version],
    queryFn: () => api<GovernanceCandidate[]>(base + '/governance-candidates'),
    enabled: choosingFact,
    retry: false,
  });

  // 选择器只查询反馈所在数据源，治理候选具有独立的确认状态。
  const facts = useQuery({
    queryKey: ['feedback-knowledge-facts', detail.issue.sourceId, factSearch, candidatePage],
    queryFn: () =>
      api<Page<FactOption>>(
        sourcePath +
          '/facts?' +
          queryString({ keyword: factSearch, pageNum: candidatePage, pageSize: candidatePageSize }),
      ),
    enabled: choosingFact && searchingFacts && Boolean(factSearch),
    retry: false,
  });
  const documents = useQuery({
    queryKey: ['feedback-knowledge-documents', detail.issue.sourceId, search, candidatePage],
    queryFn: () =>
      api<Page<KnowledgeRow>>(
        sourcePath +
          '/documents?' +
          queryString({ keyword: search, pageNum: candidatePage, pageSize: candidatePageSize }),
      ),
    enabled: mode === 'review' && route === 'KNOWLEDGE',
    retry: false,
  });
  const originDocument = useQuery({
    queryKey: ['feedback-origin-document', detail.issue.sourceId, originRevision],
    queryFn: () =>
      api<KnowledgeRow | null>(
        sourcePath + '/documents/from-revision?' + queryString({ revisionId: originRevision }),
      ),
    enabled: Boolean(originRevision) && choosingTarget && route === 'KNOWLEDGE',
    retry: false,
  });
  const candidate = useQuery({
    queryKey: ['feedback-knowledge-document', detail.issue.sourceId, selectedDocument],
    queryFn: () => api<KnowledgeDocument>(sourcePath + '/documents/' + selectedDocument),
    enabled: Boolean(selectedDocument) && mode === 'review',
    retry: false,
  });
  const chapter = useQuery({
    queryKey: [
      'feedback-knowledge-workflow-document',
      detail.issue.id,
      workflow?.scopeVersion,
      chapterPath,
    ],
    queryFn: () => api<KnowledgeDocument>(chapterPath),
    enabled: Boolean(chapterDocument) && mode === 'chapter',
    retry: false,
  });
  const basisDocument = chapterDocument;
  const basisIndex = chapterIndex;
  const hasBasisTarget = mode === 'chapter' && Boolean(basisDocument) && basisIndex != null;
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
    enabled: mode === 'assign' || mode === 'check' || mode === 'check-replace',
    retry: false,
  });
  const recommendations = Array.isArray(relatedFacts.data) ? relatedFacts.data : [];
  const matchingFacts = factSearch
    ? (facts.data?.items ?? []).flatMap(({ fact }) => (fact ? [fact] : []))
    : [];
  const candidateFacts = searchingFacts ? matchingFacts : recommendations;
  const selectedCandidate =
    rememberedFact ?? recommendations.find(({ revisionId }) => revisionId === selectedFact);
  // 搜索、分页或返回相关条目后保留已选对象，提交时仍使用同一个确切修订。
  const candidates =
    selectedCandidate &&
    !candidateFacts.some(({ revisionId }) => revisionId === selectedCandidate.revisionId)
      ? [selectedCandidate, ...candidateFacts]
      : candidateFacts;
  const fixedFact =
    workflow?.factRevisionId === selectedFact && workflow?.fact
      ? { revisionId: workflow.factRevisionId, target: workflow.fact }
      : undefined;
  const chosenFact = candidates.find(({ revisionId }) => revisionId === selectedFact) ?? fixedFact;
  const preferred = originDocument.data;
  const documentOptions =
    preferred && !search && candidatePage === 1
      ? [preferred, ...(documents.data?.items ?? []).filter(({ id }) => id !== preferred.id)]
      : (documents.data?.items ?? []);
  const reviewedDocument = candidate.data?.document;
  const visibleDocuments =
    reviewedDocument && !documentOptions.some(({ id }) => id === reviewedDocument.id)
      ? [reviewedDocument, ...documentOptions]
      : documentOptions;
  const currentDocumentRevision = candidate.data?.history?.find(
    ({ id }) => id === candidate.data?.revisionId,
  )?.number;
  const chapterOptions = candidate.data?.content.sections.map((section, value) => ({
    value,
    label: section.title,
  }));
  const original = chapter.data?.content.sections[chapterIndex ?? -1];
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
  function open(next: NonNullable<typeof mode>, check?: KnowledgeWorkflow['checks'][number]) {
    command.reset();
    setError('');
    setKeyword('');
    setFactKeyword('');
    setSearchingFacts(false);
    setCandidatePage(1);
    setRememberedFact(undefined);
    setPerson('');
    setBody(undefined);
    setManualEdit(false);
    setTask(undefined);
    setSavedDraft(undefined);
    setCheckedFingerprint(undefined);
    setBasisOnly(false);
    generationCommand.current = undefined;
    form.resetFields();
    if (next === 'review') {
      setChoosingRoute(!workflow || workflow.route === 'UNLOCATED');
      form.setFieldsValue({
        route: workflow?.route,
        basis: detail.latestReview?.note ?? undefined,
        documentId: workflow?.documentId ?? undefined,
        chapterIndex: workflow?.chapterIndex ?? undefined,
        factKey: workflow?.factRevisionId ?? undefined,
        carryCheckIds:
          workflow?.checks
            .filter((entry) => entry.state !== 'CANCELLED' || entry.hasRemainingImpact)
            .map((entry) => entry.id) ?? [],
        carryTaskIds: repairTasks
          .filter((entry) => entry.state !== 'CANCELLED' || entry.status === '影响待接续')
          .map((entry) => Number(entry.id.split(':')[1])),
      });
    }
    if (next === 'assign' && workflow) {
      form.setFieldValue('step', workflow.currentStep);
    }
    if (next === 'handoff' && workflow?.handoff) {
      form.setFieldsValue(workflow.handoff);
    }
    if (check) {
      setCheckId(check.id);
      form.setFieldsValue({ scope: check.scope, requiredStep: check.requiredStep ?? undefined });
    }
    setMode(next);
  }

  /**
   * 对已确认归因的对象变更，先向办理人明确旧阶段的处理后果。
   */
  function submit(values: Fields) {
    const fact = chosenFact;
    const changed =
      workflow &&
      workflow.route !== 'UNLOCATED' &&
      mode === 'review' &&
      (values.route !== workflow.route ||
        (values.route === 'GOVERNANCE'
          ? fact?.target.targetId !== workflow.fact?.targetId ||
            fact?.target.kind !== workflow.fact?.kind
          : values.route === 'KNOWLEDGE' &&
            (values.documentId !== workflow.documentId ||
              values.chapterIndex !== workflow.chapterIndex)));
    if (changed) {
      // 对照原范围和确认后的新范围，按提交快照列出继续保留的工作。
      const previous = routes.find(({ value }) => value === workflow.route)?.label;
      const next = routes.find(({ value }) => value === values.route)?.label;
      const previousChapter = workflow.chapters?.find(
        (item) =>
          item.documentId === workflow.documentId && item.chapterIndex === workflow.chapterIndex,
      );
      const previousFact = candidates.find(
        ({ revisionId }) => revisionId === workflow.factRevisionId,
      )?.label;
      const oldObject =
        workflow.route === 'GOVERNANCE'
          ? (previousFact ?? (workflow.factRevisionId && `治理确认 #${workflow.factRevisionId}`))
          : previousChapter && `${previousChapter.title} · ${previousChapter.sectionTitle}`;
      const nextObject =
        values.route === 'GOVERNANCE'
          ? (candidates.find(({ revisionId }) => revisionId === values.factKey)?.label ??
            (fact?.revisionId && `治理确认 #${fact.revisionId}`))
          : values.route === 'KNOWLEDGE' &&
            candidate.data?.document &&
            `${candidate.data.document.title} · ${chapterOptions?.find(({ value }) => value === values.chapterIndex)?.label ?? ''}`;
      const retained = [
        ...workflow.checks
          .filter((entry) => values.carryCheckIds?.includes(entry.id))
          .map((entry) => `补充核查 #${entry.id}`),
        ...repairTasks
          .filter((entry) => values.carryTaskIds?.includes(Number(entry.id.split(':')[1])))
          .map((entry) => entry.title),
      ];
      const assignments = workflow.steps.slice(Math.max(0, index)).filter((item) => item.delegated);
      modal.confirm({
        title: '确认归因变更',
        content: (
          <>
            {/* 保留现有弹窗布局，在同一位置核对变更前后的归因和对象。 */}
            <dl className="feedback-publication-facts">
              <div>
                <dt>原归因</dt>
                <dd>
                  {previous}
                  {oldObject && ` · ${oldObject}`}
                </dd>
              </div>
              <div>
                <dt>新归因</dt>
                <dd>
                  {next}
                  {nextObject && ` · ${nextObject}`}
                </dd>
              </div>
            </dl>
            <p>受影响的环节分派将撤回，原办理记录保留在事项历史。</p>
            {assignments.length > 0 && (
              <ul aria-label="将撤回的环节分派">
                {assignments.map((item) => (
                  <li key={item.code}>
                    {stepLabels[item.code]} · {item.handlerName}
                  </li>
                ))}
              </ul>
            )}
            {retained.length > 0 && <p>继续保留的关联任务　{retained.join('、')}</p>}
            {(detail.resolution?.result?.knowledgeBindingId ||
              workflow.chapters?.some((item) => item.bindingId)) && (
              <p>已发布内容如需撤回，请通过发布与版本办理。</p>
            )}
          </>
        ),
        onOk: () => save(values),
      });
      return;
    }
    void save(values);
  }

  /**
   * 先核对确切章节，再撤回其办理确认。收到回执后读取最新影响清单。
   */
  function reopenChapter(item: FeedbackChapter) {
    // 这次确认窗口独占命令编号。重读失败时只重读，不重复撤回已确认的命令。
    const commandId = crypto.randomUUID();
    let applied = false;
    modal.confirm({
      title: '撤回章节确认',
      content: `${item.title} · ${item.sectionTitle} 将回到待核对，其他章节继续保留确认。`,
      okText: '撤回确认',
      onOk: async () => {
        try {
          if (!applied) {
            // 重按确认核对同一命令，以收到的回执为准。
            await mutation(
              base + '/chapter-reopenings',
              'POST',
              {
                expectedVersion: detail.version,
                documentId: item.documentId,
                chapterIndex: item.chapterIndex,
                revisionId: item.confirmedRevisionId,
              },
              'feedback.process',
              commandId,
            );
            applied = true;
          }
          await refresh();
          void message.success('已退回章节核对');
        } catch (failure) {
          // 保留确认框的重试入口，业务版本变化时重新打开详情核对。
          void message.error(
            failure instanceof Error ? readErrorMessage(failure) : '暂时无法撤回确认',
          );
          throw failure;
        }
      },
    });
  }

  /**
   * 核查、分派和完成环节共用原命令回执及返回刷新。
   */
  async function save(values: Fields) {
    setBusy(true);
    setError('');
    try {
      if (mode === 'review') {
        // 使用已经固定的候选，分页和搜索不会改变本次写入的修订。
        const fact = chosenFact;
        await command.send(
          base + '/reviews',
          {
            route: values.route,
            review: {
              expectedVersion: detail.version,
              basis: values.basis,
              rootCause: detail.latestReview?.rootCause ?? undefined,
            },
            fact: fact?.target,
            factRevisionId: fact?.revisionId,
            documentId: values.documentId,
            documentRevisionId: candidate.data?.revisionId,
            chapterIndex: values.chapterIndex,
            carryCheckIds: values.carryCheckIds,
            carryTaskIds: values.carryTaskIds,
          },
          'feedback.process',
        );
      } else if (mode === 'assign') {
        await command.send(
          base + '/assignments',
          { expectedVersion: detail.version, step: values.step, handlerId: values.handlerId },
          'feedback.assign',
        );
      } else if (mode === 'check' || mode === 'check-replace') {
        await command.send(
          base + '/checks',
          {
            expectedVersion: detail.version,
            handlerId: values.handlerId,
            requiredStep: values.requiredStep,
            scope: values.scope,
            ...(mode === 'check-replace' && { replacesCheckId: checkId }),
          },
          'feedback.process',
        );
      } else if (mode === 'check-cancel') {
        await command.send(
          base + '/checks/' + checkId + '/cancellations',
          {
            expectedVersion: detail.version,
            status: 'CANCELLED',
            reason: values.reason,
            remainingImpact: values.scope,
            remainingImpactCovered: values.remainingImpactCovered ?? false,
          },
          'feedback.process',
        );
      } else if (mode === 'check-result') {
        await command.send(
          base + '/checks/' + checkId + '/results',
          { expectedVersion: detail.version, reason: values.reason },
          'feedback.process',
        );
      } else if (mode === 'handoff') {
        await command.send(
          base + '/handoffs',
          {
            expectedVersion: detail.version,
            team: values.team,
            reference: values.reference,
            accepted: Boolean(values.accepted),
          },
          'feedback.process',
        );
      }
      await refresh();
      setMode(undefined);
      void message.success('已保存');
    } catch (failure) {
      setError(failure instanceof Error ? readErrorMessage(failure) : '办理请求失败');
    } finally {
      setBusy(false);
    }
  }

  /**
   * 治理修订已经正式确认后，进入本轮完整影响清单。
   */
  async function openAffected(enter = true) {
    setBusy(true);
    setError('');
    try {
      await command.send(
        base + '/advancements',
        { expectedVersion: detail.version },
        'feedback.process',
      );
      await refresh();
      if (enter) open('affected');
    } catch (failure) {
      setError(failure instanceof Error ? readErrorMessage(failure) : '无法核对受影响章节');
    } finally {
      setBusy(false);
    }
  }

  /**
   * 不同章节的对照、生成和确认都绑定实际选中条目。
   */
  function editAffected(item: FeedbackChapter, onlyBasis: boolean) {
    open('chapter');
    setEditingChapter(item);
    setBasisOnly(onlyBasis);
  }

  /**
   * 从影响清单打开的章节继续在清单里处理其他文档。
   */
  function closeChapter() {
    setEditingChapter(undefined);
    setMode(editingChapter && workflow?.route === 'GOVERNANCE' ? 'affected' : undefined);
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
    if (!workflow || !editingChapter || !chapter.data || !canSaveChapter) return;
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
            scopeVersion: workflow.scopeVersion,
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
      closeChapter();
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

  const index = workflow?.steps.findIndex((item) => item.code === workflow.currentStep) ?? -1;
  const step = workflow?.currentStep;
  const affected = workflow?.chapters ?? [];
  const isReviewPage = mode === 'review';
  const isImpactPage =
    mode === 'affected' ||
    (mode === 'chapter' && workflow?.route === 'GOVERNANCE' && Boolean(editingChapter));
  const workspaceHeading = useRef<HTMLHeadingElement>(null);
  // 进入独立办理页面后，让键盘和读屏从该页面的标题开始。
  useEffect(() => {
    if (isReviewPage || isImpactPage) workspaceHeading.current?.focus({ preventScroll: true });
  }, [isReviewPage, isImpactPage]);
  const remaining = affected.filter((item) => !item.confirmedRevisionId);
  const verification = detail.resolution?.verification;
  const stageActions =
    workflow?.canWork &&
    (step === 'DOCUMENT' ? (
      affected.length > 0 && (
        <Button
          type="primary"
          onClick={() =>
            workflow.route === 'GOVERNANCE' ? open('affected') : editAffected(affected[0], false)
          }
        >
          {workflow.route === 'GOVERNANCE' ? '核对受影响文档' : '修订知识章节'}
        </Button>
      )
    ) : step === 'RELEASE' ? (
      affected.length > 0 && (
        <Button type="primary" onClick={() => open('affected')}>
          核对并发布
        </Button>
      )
    ) : step === 'EXISTING' ? (
      <Button type="primary" onClick={() => onAction?.('knowledge')}>
        核对已生效版本
      </Button>
    ) : step === 'HANDOFF' ? (
      <Button type="primary" onClick={() => open('handoff')}>
        {workflow.handoff ? '更新交接记录' : '记录移交'}
      </Button>
    ) : step === 'EXTERNAL_WAIT' ? (
      <Button
        type="primary"
        onClick={() => onAction?.(workflow.route === 'SOURCE_DATA' ? 'source' : 'result')}
      >
        登记修复结果
      </Button>
    ) : step === 'VERIFY' || step === 'EXTERNAL_VERIFY' ? (
      <Button
        type="primary"
        disabled={!detail.resolution?.canVerify}
        onClick={() => onAction?.('verify')}
      >
        {step === 'VERIFY' ? '用原问题复验' : '复验实际修复'}
      </Button>
    ) : step === 'CLOSE' || step === 'EXPLAIN' ? (
      <Button type="primary" onClick={() => onAction?.(step === 'CLOSE' ? 'resolve' : 'explain')}>
        {step === 'CLOSE' ? '结案并回告' : '说明并结案'}
      </Button>
    ) : null);
  const canReview = (workflow?.canReview ?? detail.canReview) && !detail.evidenceRestricted;
  const canAssignStage = Boolean(
    workflow?.canAssign && index >= 0 && !['CLOSE', 'EXPLAIN'].includes(step ?? ''),
  );
  const stagePrimary =
    canReview && workState(detail, workflow) === 'LOCATE' ? (
      <Button type="primary" onClick={() => open('review')}>
        核查并确认归因
      </Button>
    ) : workState(detail, workflow) === 'WAITING' && viewEvidence ? (
      <Button type="primary" onClick={viewEvidence}>
        查看补充进度
      </Button>
    ) : workState(detail, workflow) === 'DONE' && viewRecords ? (
      <Button type="primary" onClick={viewRecords}>
        查看处理结果
      </Button>
    ) : step === 'GOVERNANCE' && workflow?.canWork && workflow.fact ? (
      workflow.governanceRevised ? (
        <Button type="primary" loading={busy} onClick={() => void openAffected()}>
          核对受影响文档
        </Button>
      ) : (
        <Button type="primary" onClick={() => setEditingGovernance(true)}>
          修改治理条目
        </Button>
      )
    ) : step === 'RELEASE' &&
      workflow?.canReopenChapter &&
      !workflow.canWork &&
      affected.length > 0 ? (
      <Button type="primary" onClick={() => open('affected')}>
        核对待发布章节
      </Button>
    ) : (
      stageActions
    );
  const showReviewBasis =
    !choosingRoute &&
    Boolean(route) &&
    (route !== 'GOVERNANCE' || Boolean(selectedFact)) &&
    (route !== 'KNOWLEDGE' || selectedChapter != null);
  const routeLabel = routes.find((entry) => entry.value === route)?.label;
  const workForm = (
    <Form form={form} layout="vertical" onFinish={submit}>
      {mode === 'review' && (
        <>
          <h3 className="feedback-route-heading">问题归因</h3>
          {!choosingRoute && routeLabel && (
            <div className="feedback-chosen-route">
              <strong>{routeLabel}</strong>
              <Button type="link" onClick={() => setChoosingRoute(true)}>
                更改归因
              </Button>
            </div>
          )}
          <Form.Item name="route" hidden rules={[{ required: true }]}>
            <Input />
          </Form.Item>
          {choosingRoute && (
            <div className="feedback-route-options">
              {routes.map(({ value, label }) => (
                <Button
                  key={value}
                  aria-pressed={route === value}
                  onClick={() => {
                    // 归因改变才清掉旧候选，重复选择同一归因直接回到原对象。
                    if (value !== route) {
                      form.setFieldsValue({
                        route: value,
                        factKey: undefined,
                        documentId: undefined,
                        chapterIndex: undefined,
                      });
                      setFactKeyword('');
                      setSearchingFacts(false);
                      setKeyword('');
                      setCandidatePage(1);
                      setRememberedFact(undefined);
                    }
                    setChoosingRoute(false);
                  }}
                >
                  {label}
                </Button>
              ))}
            </div>
          )}
          {!choosingRoute && route === 'KNOWLEDGE' && (
            <label className="feedback-candidate-search">
              检索同源候选
              <Input
                value={keyword}
                maxLength={120}
                onChange={(event) => {
                  // 新条件从第一批同源候选开始查找，已选对象仍可核对。
                  setKeyword(event.target.value);
                  setCandidatePage(1);
                }}
              />
            </label>
          )}
          {choosingFact && (
            <section aria-label="确认本次修改对象">
              <header className="feedback-candidate-heading">
                <h4>{searchingFacts ? '同源治理条目' : '相关治理条目'}</h4>
                <Button type="link" onClick={() => setSearchingFacts(!searchingFacts)}>
                  {searchingFacts ? '返回相关条目' : '搜索同源条目'}
                </Button>
              </header>
              {searchingFacts && (
                <label className="feedback-candidate-search">
                  搜索同源治理条目
                  <Input
                    value={factKeyword}
                    placeholder="输入字段、指标或治理条目名称"
                    maxLength={120}
                    onChange={(event) => {
                      setFactKeyword(event.target.value);
                      setCandidatePage(1);
                    }}
                  />
                </label>
              )}
              <ReadState
                loading={
                  searchingFacts ? Boolean(factSearch) && facts.isPending : relatedFacts.isPending
                }
                error={searchingFacts ? (factSearch ? facts.error : null) : relatedFacts.error}
                retry={searchingFacts ? facts.refetch : relatedFacts.refetch}
              >
                {/* 同一个表单字段承接相关候选和手动搜索，首次查看仍由办理人选择。 */}
                <Form.Item
                  name="factKey"
                  rules={[{ required: true, message: '请选择本次修改对象' }]}
                >
                  <Radio.Group
                    aria-label="本次修改对象"
                    className="feedback-candidate-list"
                    onChange={(event) =>
                      setRememberedFact(
                        candidates.find(({ revisionId }) => revisionId === event.target.value),
                      )
                    }
                  >
                    {candidates.map((item) => {
                      const recommendation = recommendations.find(
                        ({ revisionId }) => revisionId === item.revisionId,
                      );
                      return (
                        <Radio key={item.revisionId} value={item.revisionId}>
                          <strong>{item.label}</strong>
                          <small className="muted feedback-candidate-basis">
                            {recommendation
                              ? candidateBasisLabels[recommendation.basis]
                              : '同源已确认条目'}
                            {recommendation?.matchedText &&
                              recommendation.matchedText !== item.label &&
                              ` · ${recommendation.matchedText}`}
                            {recommendation?.previousRevisionId &&
                              recommendation.previousRevisionId !== item.revisionId &&
                              ` · 历史修订 #${recommendation.previousRevisionId}`}
                            {' · 当前确认修订 #'}
                            {item.revisionId}
                          </small>
                        </Radio>
                      );
                    })}
                  </Radio.Group>
                </Form.Item>
                {candidateFacts.length === 0 && (!searchingFacts || factSearch) && (
                  <span className="muted">
                    {searchingFacts ? '未找到匹配的治理条目' : '暂无可推荐的治理条目'}
                  </span>
                )}
                {searchingFacts && factSearch && (
                  <Pagination
                    aria-label="同源候选分页"
                    size="small"
                    current={candidatePage}
                    pageSize={candidatePageSize}
                    total={facts.data?.total ?? 0}
                    showSizeChanger={false}
                    hideOnSinglePage
                    onChange={setCandidatePage}
                  />
                )}
              </ReadState>
              {candidateFacts.length === 0 && (
                <Button
                  type="link"
                  onClick={() => form.setFieldsValue({ route: 'UNLOCATED', factKey: undefined })}
                >
                  暂未确认对象
                </Button>
              )}
            </section>
          )}
        </>
      )}
      {mode === 'review' && route === 'KNOWLEDGE' && !choosingRoute && (
        <>
          <Form.Item name="documentId" label="同源知识文档" rules={[{ required: true }]}>
            <Radio.Group
              className="feedback-candidate-list"
              onChange={() => form.setFieldValue('chapterIndex', undefined)}
            >
              {visibleDocuments.map(({ id, title, headRevisionId }) => (
                <Radio key={id} value={id}>
                  <strong>{title}</strong>
                  <small className="muted feedback-candidate-basis">
                    {id === preferred?.id
                      ? `原问引用 r${detail.question?.evidence?.revision}`
                      : '同源文档'}
                    {headRevisionId &&
                      (id === selectedDocument && currentDocumentRevision != null
                        ? ` · 当前可修订 r${currentDocumentRevision}`
                        : ` · 当前可修订 #${headRevisionId}`)}
                  </small>
                </Radio>
              ))}
            </Radio.Group>
          </Form.Item>
          {selectedDocument && (
            <ReadState
              loading={candidate.isPending}
              error={candidate.error}
              retry={candidate.refetch}
            >
              <Form.Item name="chapterIndex" label="修订章节" rules={[{ required: true }]}>
                <Select loading={candidate.isFetching} options={chapterOptions} />
              </Form.Item>
            </ReadState>
          )}
        </>
      )}
      {/* 无可确认对象时可直接改为待定位，检索错误仍可在原上下文重试。 */}
      {choosingTarget && route === 'KNOWLEDGE' && !choosingRoute && (
        <ReadState loading={documents.isPending} error={documents.error} retry={documents.refetch}>
          {!documentOptions.length && (
            <Space>
              <span className="muted">当前没有可确认的候选</span>
              <Button
                type="link"
                onClick={() =>
                  form.setFieldsValue({
                    route: 'UNLOCATED',
                    factKey: undefined,
                    documentId: undefined,
                    chapterIndex: undefined,
                  })
                }
              >
                暂未确认对象
              </Button>
            </Space>
          )}
          <Pagination
            aria-label="同源候选分页"
            size="small"
            current={candidatePage}
            pageSize={candidatePageSize}
            total={documents.data?.total ?? 0}
            showSizeChanger={false}
            hideOnSinglePage
            onChange={setCandidatePage}
          />
        </ReadState>
      )}
      {mode === 'review' && showReviewBasis && (
        <>
          <Form.Item
            name="basis"
            label={route === 'UNLOCATED' ? '已发现的线索' : '核查结论与依据'}
            rules={[{ required: true, whitespace: true }]}
          >
            <Input.TextArea rows={3} maxLength={1000} />
          </Form.Item>
          {Boolean(workflow?.checks.length) && (
            <Form.Item name="carryCheckIds" label="变更后保留的核查">
              <Checkbox.Group
                options={workflow?.checks
                  .filter((entry) => entry.state !== 'CANCELLED' || entry.hasRemainingImpact)
                  .map((entry) => ({
                    value: entry.id,
                    label: entry.scope ?? '补充核查',
                  }))}
              />
            </Form.Item>
          )}
          {repairTasks.some(
            (entry) => entry.state !== 'CANCELLED' || entry.status === '影响待接续',
          ) && (
            <Form.Item name="carryTaskIds" label="变更后保留的关联修复">
              <Checkbox.Group
                options={repairTasks
                  .filter((entry) => entry.state !== 'CANCELLED' || entry.status === '影响待接续')
                  .map((entry) => ({ value: Number(entry.id.split(':')[1]), label: entry.title }))}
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
      {(mode === 'check' || mode === 'check-replace') && (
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
              disabled={mode === 'check-replace'}
              allowClear
              placeholder="仅作参考"
              options={workflow?.steps.slice(Math.max(0, index)).map((item) => ({
                value: item.code,
                label: stepLabels[item.code] + '前核齐',
              }))}
            />
          </Form.Item>
          <Form.Item name="scope" label="核查范围" rules={[{ required: true, whitespace: true }]}>
            <Input.TextArea rows={3} maxLength={600} readOnly={mode === 'check-replace'} />
          </Form.Item>
        </>
      )}
      {mode === 'check-cancel' && (
        <>
          <Form.Item name="reason" label="取消原因" rules={[{ required: true, whitespace: true }]}>
            <Input.TextArea rows={3} maxLength={1000} />
          </Form.Item>
          {workflow?.checks.find((entry) => entry.id === checkId)?.requiredStep && (
            <>
              <Form.Item name="scope" label="剩余影响">
                <Input.TextArea rows={2} maxLength={600} />
              </Form.Item>
              <Form.Item name="remainingImpactCovered" valuePropName="checked">
                <Checkbox>已确认剩余影响已覆盖</Checkbox>
              </Form.Item>
            </>
          )}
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
      {mode === 'handoff' && (
        <>
          <Form.Item name="team" label="接手团队" rules={[{ required: true, whitespace: true }]}>
            <Input maxLength={120} />
          </Form.Item>
          <Form.Item
            name="reference"
            label="交接依据或工单号"
            rules={[{ required: true, whitespace: true }]}
          >
            <Input maxLength={160} />
          </Form.Item>
          <Form.Item name="accepted" valuePropName="checked">
            <Checkbox>接手方已经确认</Checkbox>
          </Form.Item>
        </>
      )}
    </Form>
  );

  const workspace = isReviewPage ? (
    <section className="feedback-workspace" aria-label="核查并确认归因">
      <header>
        <h2 ref={workspaceHeading} tabIndex={-1}>
          核查并确认归因
        </h2>
        <p className="muted">
          {detail.issue.sourceName} · 关联反馈 #{detail.issue.id}
        </p>
      </header>
      <div className="feedback-workspace-body feedback-triage-columns">
        <section aria-label="原问题与证据">
          <h3>原问题与证据</h3>
          <dl className="feedback-triage-evidence">
            <dt>原问题</dt>
            <dd>{detail.question?.question ?? '原问题受限或不可用'}</dd>
            {originalResponse && (
              <>
                <dt>当时的回答</dt>
                <dd>{originalResponse}</dd>
              </>
            )}
            {detail.question?.evidence && (
              <div className="feedback-source-reference">
                <dt>原回答实际引用</dt>
                <dd>
                  {detail.question.evidence.title} · r{detail.question.evidence.revision}
                </dd>
              </div>
            )}
            {detail.question?.scope && (
              <>
                <dt>查询范围</dt>
                <dd>{detail.question.scope}</dd>
              </>
            )}
          </dl>
          {requestSupplement && (
            <Button type="link" onClick={requestSupplement}>
              请求用户补充
            </Button>
          )}
        </section>
        <section aria-label="问题归因">
          {error && <Alert type="error" showIcon title={error} />}
          {workForm}
        </section>
      </div>
      <footer>
        <Button onClick={() => setMode(undefined)}>返回事项 #{detail.issue.id}</Button>
        <Button
          type="primary"
          loading={busy}
          disabled={!showReviewBasis || !route}
          onClick={() => form.submit()}
        >
          {route === 'UNLOCATED'
            ? '保存线索'
            : route === 'GOVERNANCE' || route === 'KNOWLEDGE'
              ? '确认归因和对象'
              : '确认归因'}
        </Button>
      </footer>
    </section>
  ) : isImpactPage ? (
    <section className="feedback-workspace" aria-label="核对受影响的知识文档">
      <header>
        <h2 ref={workspaceHeading} tabIndex={-1}>
          核对受影响的知识文档
        </h2>
        <p className="muted">
          {detail.issue.sourceName} · 关联反馈 #{detail.issue.id}
        </p>
      </header>
      <div className="feedback-workspace-body feedback-impact">
        <div className="feedback-impact-summary">
          <span>按章节引用反查</span>
          <strong>{new Set(remaining.map((item) => item.documentId)).size} 篇待核对</strong>
        </div>
        {verification?.decision === 'FAILED' && remaining.length > 0 && (
          <p className="feedback-impact-rework">
            复验未通过{verification.actual && ` · ${verification.actual}`}
          </p>
        )}
        <Table<FeedbackChapter>
          className="feedback-impact-table"
          size="small"
          pagination={false}
          dataSource={affected}
          rowKey={(item) => item.documentId + ':' + item.chapterIndex}
          columns={[
            {
              title: '知识文档与章节',
              render: (_, item) => (
                <>
                  <strong>{item.title}</strong>
                  <small title={'当前版本 ' + item.baselineRevisionId}>{item.sectionTitle}</small>
                </>
              ),
            },
            {
              title: '需要处理',
              render: (_, item) =>
                item.bindingId ? '已核对正文与治理依据' : '核对章节正文与新治理依据',
            },
            {
              title: '进度',
              render: (_, item) => (
                <Tag color={item.confirmedRevisionId ? 'success' : 'processing'}>
                  {item.bindingId ? '已发布' : item.confirmedRevisionId ? '已确认' : '待核对'}
                </Tag>
              ),
            },
            {
              title: '操作',
              render: (_, item) =>
                item.confirmedRevisionId ? (
                  <Space wrap>
                    <Link
                      target="_blank"
                      rel="noreferrer"
                      to={
                        '/knowledge/' +
                        item.documentId +
                        '?' +
                        queryString({
                          source: detail.issue.sourceId,
                          revisionId: item.confirmedRevisionId,
                        })
                      }
                    >
                      查看章节
                    </Link>
                    {workflow?.canReopenChapter && !item.bindingId && (
                      <Button type="link" onClick={() => reopenChapter(item)}>
                        撤回确认
                      </Button>
                    )}
                  </Space>
                ) : (
                  <Space wrap>
                    <Button
                      type="link"
                      disabled={!workflow?.canWork}
                      onClick={() => editAffected(item, false)}
                    >
                      处理章节
                    </Button>
                    <Button
                      type="link"
                      disabled={!workflow?.canWork}
                      onClick={() => editAffected(item, true)}
                    >
                      核对依据
                    </Button>
                  </Space>
                ),
            },
          ]}
        />
      </div>
      <footer>
        <Button onClick={() => setMode(undefined)}>返回事项 #{detail.issue.id}</Button>
        {step === 'RELEASE' && workflow?.canWork && remaining.length === 0 && (
          <Button type="primary" onClick={() => setPublishing(true)}>
            核对并发布
          </Button>
        )}
      </footer>
    </section>
  ) : null;

  // 补充核查加入当前事项任务表，保留实际结论和环节依赖。
  const tasks: FeedbackTaskEntry[] = [
    ...(workflow?.checks.map((entry) => ({
      id: 'check:' + entry.id,
      title: '补充核查 · 任务 #' + entry.id,
      owner: entry.handlerName,
      state: entry.state === 'CANCELLED' ? 'CANCELLED' : entry.result ? 'RESOLVED' : 'IN_PROGRESS',
      status: entry.hasRemainingImpact
        ? '影响待接续'
        : entry.state === 'CANCELLED'
          ? '已取消'
          : entry.state === 'PAUSED'
            ? '暂停'
            : entry.result
              ? '已核查'
              : '待核查',
      note: entry.scope ?? '核查范围受限',
      dependency: entry.requiredStep ? stepLabels[entry.requiredStep] + '前核齐' : '仅作参考',
      body: entry.canCancel ? (
        <Button type="link" onClick={() => open('check-cancel', entry)}>
          取消关联任务
        </Button>
      ) : entry.result ? (
        <p className="feedback-text">{entry.result}</p>
      ) : undefined,
      primary:
        entry.hasRemainingImpact && workflow.canReview ? (
          <Button type="primary" onClick={() => open('check-replace', entry)}>
            安排剩余影响
          </Button>
        ) : entry.canSubmit ? (
          <Button
            type="primary"
            onClick={() => {
              // 提交入口始终绑定当前选中的实际核查记录。
              open('check-result', entry);
            }}
          >
            提交核查结论
          </Button>
        ) : (entry.result || entry.state === 'CANCELLED') && viewRecords ? (
          <Button type="primary" onClick={viewRecords}>
            查看关联记录
          </Button>
        ) : undefined,
    })) ?? []),
    ...repairTasks,
  ];
  // 当期环节先等必要核查，复验和结案前再核齐关联修复。
  const blockingCheck = workflow?.checks.find(
    (check) => (check.state === 'OPEN' || check.hasRemainingImpact) && check.requiredStep === step,
  );
  const blockedTask =
    workState(detail, workflow) === 'WAITING'
      ? undefined
      : blockingCheck
        ? tasks.find((task) => task.id === 'check:' + blockingCheck.id)
        : step && ['VERIFY', 'EXTERNAL_VERIFY', 'CLOSE', 'EXPLAIN'].includes(step)
          ? repairTasks.find(
              (task) =>
                task.status === '影响待接续' ||
                (['IN_PROGRESS', 'SUBMITTED'].includes(task.state) && task.status !== '复验通过'),
            )
          : undefined;
  const selectedTask = taskId
    ? tasks.find((task) => task.id === taskId)
    : openMyTask
      ? blockedTask?.primary
        ? blockedTask
        : tasks.find(
            (task) => task.primary && !['已核查', '已取消', '复验通过'].includes(task.status),
          )
      : undefined;
  const primaryAction = selectedTask ? (
    selectedTask.primary
  ) : blockedTask ? (
    <Button type="primary" onClick={() => onSelectTask(blockedTask.id)}>
      查看任务 #{blockedTask.id.split(':')[1]}
    </Button>
  ) : (
    stagePrimary
  );

  return (
    <>
      {workspace &&
        (workspaceRoot?.current ? createPortal(workspace, workspaceRoot.current) : workspace)}
      {publishing && (
        <FeedbackPublication
          detail={detail}
          chapters={affected}
          close={() => setPublishing(false)}
          refresh={async () => {
            await refresh();
            setMode(undefined);
          }}
        />
      )}
      {editingGovernance && workflow?.fact && (
        <FeedbackGovernanceDialog
          detail={detail}
          target={workflow.fact}
          close={() => setEditingGovernance(false)}
          confirmed={async () => {
            await openAffected(false);
            await refresh();
            setEditingGovernance(false);
          }}
        />
      )}
      <div hidden={Boolean(workspace && !workspaceRoot)}>
        {primaryAction &&
          (primarySlot
            ? createPortal(primaryAction, primarySlot)
            : !workspaceRoot && primaryAction)}
        <FeedbackWorkPanel
          detail={detail}
          workflow={workflow}
          error={!mode && error ? <Alert type="error" showIcon title={error} /> : null}
          updateReview={canReview ? () => open('review') : undefined}
          requestSupplement={requestSupplement}
          openAssignment={canAssignStage ? () => open('assign') : undefined}
          addCheck={
            workflow?.canReview && !['DONE', 'LOCATE', 'EXPLAIN'].includes(step ?? '')
              ? () => open('check')
              : undefined
          }
          addRepair={
            workflow?.canReview && !['DONE', 'LOCATE', 'EXPLAIN'].includes(step ?? '')
              ? addRepair
              : undefined
          }
          tasks={tasks}
          selectedTask={selectedTask}
          blockedTask={blockedTask}
          onSelectTask={onSelectTask}
        >
          {children}
        </FeedbackWorkPanel>
      </div>
      {mode && !isReviewPage && mode !== 'affected' && (
        <Modal
          open
          centered
          rootClassName="feedback-dialog-root"
          width={mode === 'chapter' ? (basisOnly ? 640 : 848) : mode === 'assign' ? 520 : 600}
          className={`feedback-reference-dialog${mode === 'chapter' ? ' feedback-chapter-dialog' : ''}`}
          title={
            mode === 'assign'
              ? '分派环节'
              : mode === 'check'
                ? '新增补充核查'
                : mode === 'check-replace'
                  ? '安排剩余影响'
                  : mode === 'check-cancel'
                    ? '取消关联任务'
                    : mode === 'check-result'
                      ? '提交核查结论'
                      : mode === 'handoff'
                        ? '记录移交与接手'
                        : basisOnly
                          ? '核对章节依据'
                          : '修订知识章节'
          }
          onCancel={() => (mode === 'chapter' ? closeChapter() : setMode(undefined))}
          mask={{ closable: false }}
          confirmLoading={busy}
          okText={
            mode === 'chapter'
              ? basisOnly
                ? '确认更新依据'
                : '确认章节修订'
              : mode === 'check-cancel'
                ? '确认取消'
                : mode === 'check-replace'
                  ? '确认接续'
                  : '确认'
          }
          okButtonProps={{
            disabled: mode === 'chapter' && !canSaveChapter,
          }}
          onOk={() => (mode === 'chapter' ? void saveChapter() : form.submit())}
          footer={
            mode === 'chapter' && original
              ? (_, { CancelBtn, OkBtn }) => (
                  <div className="feedback-chapter-footer">
                    {(basisOnly || editVisible) && (
                      <Checkbox
                        checked={checked}
                        disabled={!readyBasis || !sameDocument}
                        onChange={(event) =>
                          setCheckedFingerprint(
                            event.target.checked
                              ? (basis.data?.fingerprint ?? undefined)
                              : undefined,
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
          {mode === 'chapter' ? (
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
                            rows={6}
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
          ) : (
            workForm
          )}
        </Modal>
      )}
    </>
  );
}
