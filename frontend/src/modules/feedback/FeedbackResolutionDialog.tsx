import {
  Alert,
  Button,
  Checkbox,
  Descriptions,
  Form,
  Input,
  Modal,
  Radio,
  Segmented,
  Select,
} from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState, type ComponentRef } from 'react';
import { Link } from 'react-router';
import { selectSearchIcon, useAppFeedback } from '../../shared/controlAccessibility';
import { api, ApiError, queryString } from '../../shared/api';
import { pollingRead } from '../../shared/polling';
import { applyFormError } from '../../shared/formErrors';
import { LoadingStatus } from '../../shared/LoadingIndicator';
import { useReturnFocus } from '../../shared/useReturnFocus';
import { isUuid } from '../../shared/uuid';
import type { Page } from '../../shared/contracts';
import type { QueryAccepted } from '../query/types';
import { closeReasons, statusLabels, type FeedbackTask, type IssueDetail } from './types';
import { useFeedbackCommand } from './useFeedbackCommand';

/** 后台只开放当前服务端确认的工作动作。 */
export type ResolutionAction = 'result' | 'knowledge' | 'source' | 'verify' | 'resolve' | 'explain';

/** 配置明确共用动作权限、行文和接口地址。 */
const actions = {
  result: {
    title: '技术处理',
    path: 'results',
    permission: 'feedback.process',
    flag: 'canSubmitResult',
  },
  knowledge: {
    title: '提交治理结果',
    path: 'knowledge-results',
    permission: 'feedback.process',
    flag: 'canSubmitKnowledge',
  },
  source: {
    title: '源数据处理',
    path: 'source-results',
    permission: 'feedback.process',
    flag: 'canSaveSourceData',
  },
  verify: {
    title: '登记人工复验',
    path: 'verifications',
    permission: 'feedback.verify',
    flag: 'canVerify',
  },
  resolve: {
    title: '验证结案并回告',
    path: 'closures',
    permission: 'feedback.close',
    flag: 'canResolve',
  },
  explain: {
    title: '说明并结案',
    path: 'closures',
    permission: 'feedback.close',
    flag: 'canCloseOther',
  },
} as const;

/** 技术影响范围和回告原因使用与服务端相同的明确编码。 */
export const impactLabels: Record<string, string> = {
  DISPLAY: '展示与表述',
  CONNECTION: '连接与配置',
  QUERY_SAFETY: '查询与安全',
  KNOWLEDGE: '业务知识',
  SOURCE_DATA: '源数据修正',
};

/** 表单仅发送选中动作所需字段，隐藏的回归内容不参与写入。 */
type Values = {
  /** 用于修正原问题的生效版本绑定。 */
  bindingId?: string;
  /** 本次处理对原问题的影响。 */
  impact?: string;
  /** 已经完成的实际处理内容。 */
  summary?: string;
  /** 复核处理结果所用的方法。 */
  checkMethod?: string;
  /** 支持修复生效的记录或凭据。 */
  reference?: string;
  /** 处理人是否已核实修正生效。 */
  effectiveConfirmed?: boolean;
  /** 实际执行的回归范围与结果。 */
  regression?: string;
  /** 是否已确认回归通过。 */
  regressionPassed?: boolean;
  /** 通过或退回的复验判断。 */
  decision?: string;
  /** 复验覆盖的业务范围。 */
  testScope?: string;
  /** 独立对照得到的期望值。 */
  expected?: string;
  /** 实际运行或人工核实的结果。 */
  actual?: string;
  /** 得出判断的独立数据依据。 */
  dataBasis?: string;
  /** 指定知识主线的实际返工环节。 */
  returnStep?: 'GOVERNANCE' | 'DOCUMENT';
  /** 失败后明确选择的文档与章节。 */
  returnTarget?: string;
  /** 当前处理动作的必要原因。 */
  reason?: string;
  /** 说明结案给出的业务判断。 */
  conclusion?: string;
  /** 支持结案结论的事实。 */
  basis?: string;
  /** 源系统目前所处的跟进、等待或已生效阶段。 */
  progressStage?: 'WORKING' | 'WAITING' | 'EFFECTIVE';
  /** 本次排查、沟通和核对所完成的工作。 */
  workDone?: string;
  /** 待源系统或记录人继续办理的动作。 */
  nextStep?: string;
  /** 实际修正源数据的人员或团队。 */
  repairer?: string;
  /** 区分人工核对和实际运行的问数复验。 */
  sourceRecheckMode?: 'MANUAL' | 'QUESTION';
};

/** 结案预览只含受控模板和确切接收人。 */
type Preview = {
  /** 本次结案预览所依据的版本。 */
  version: number;
  /** 回告接收人的人员编号。 */
  recipientId: string;
  /** 核对时显示的接收人姓名。 */
  recipientName: string;
  /** 服务端选用的通知模板。 */
  template: string;
  /** 当前授权下允许发送的回告。 */
  message: string;
  /** 合并事项按原提问人分别确认回告。 */
  recipients?: {
    /** 回告接收人的人员编号。 */
    recipientId: string;
    /** 核对时显示的接收人姓名。 */
    recipientName: string;
    /** 服务端选用的通知模板。 */
    template: string;
    /** 当前授权下允许发送的回告。 */
    message: string;
  }[];
  /** 核对全组接收人及模板的确认值。 */
  confirmation?: string | null;
};

/**
 * 只解析本站同源工作台的轮次，不访问粘贴的地址。归属和实际业务范围由服务端复核。
 */
function previousRequest(link: string, source: string) {
  try {
    // 同时接受浏览器地址栏和站内相对地址。
    const url = new URL(link.trim(), window.location.origin);
    const id = url.searchParams.get('request');
    if (
      url.origin === window.location.origin &&
      url.pathname === '/query' &&
      url.searchParams.get('source') === source &&
      isUuid(id)
    ) {
      // 只向复验接口提交轮次编号，保留链接的来源和路径约束。
      return id;
    }
  } catch {
    // 不完整地址不能形成复验命令。
    return undefined;
  }
}

/**
 * 澄清、取消和失败都停止等待，可以重新发起问数。
 */
function isRunning(state: string | undefined) {
  return (
    !state ||
    ['QUEUED', 'RETRIEVING', 'GENERATING', 'CHECKING', 'EXECUTING', 'FINALIZING'].includes(state)
  );
}

/**
 * 通用多行文本保持字段校验、焦点和最大长度一致。
 */
function TextField({
  name,
  label,
  max = 1000,
  optional = false,
}: {
  /** 对应提交字段。 */
  name: keyof Values;
  /** 办理人看到的字段名称。 */
  label: string;
  /** 限制该项输入的字符数。 */
  max?: number;
  /** 本次动作是否允许省略。 */
  optional?: boolean;
}) {
  return (
    <Form.Item
      name={name}
      label={label}
      rules={optional ? [] : [{ required: true, whitespace: true, message: `请填写${label}` }]}
    >
      <Input.TextArea rows={2} maxLength={max} />
    </Form.Item>
  );
}

/**
 * 核对接收人和模板后才写结案，回包不明继续使用原命令。
 */
export function FeedbackResolutionDialog({
  kind,
  detail,
  task,
  knowledgeRoute,
  refresh,
  close,
}: {
  /** 当前待登记的结果、复验或结案动作。 */
  kind: ResolutionAction;
  /** 主事项和已核实的处理依据。 */
  detail: IssueDetail;
  /** 单独办理的任务，主线操作时为空。 */
  task?: FeedbackTask;
  /** 只有在事项知识主线复验失败时才显示定向退回。 */
  knowledgeRoute?: 'GOVERNANCE' | 'KNOWLEDGE';
  /** 保存完成时标记已确认的写入，普通重读不产生队列返回反馈。 */
  refresh: (reason?: 'saved') => Promise<IssueDetail | undefined>;
  /** 关闭本次办理。 */
  close: () => void;
}) {
  useReturnFocus();
  const [form] = Form.useForm<Values>();
  const decision = Form.useWatch('decision', form);
  const returnStep = Form.useWatch('returnStep', form);
  const { message } = useAppFeedback();
  const [version, setVersion] = useState(detail.version);
  const [reviewedPreview, setPreview] = useState<{
    /** 核对过的接收人和回告正文。 */
    notice: Preview;
    /** 与回告预览对应的表单快照。 */
    values: Values;
  }>();
  const [editClosure, setEditClosure] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [stale, setStale] = useState(false);
  const { uncertain, send } = useFeedbackCommand(refresh);
  const [launched, setLaunched] = useState<string>();
  const replayCommand = useRef<string | undefined>(undefined);
  const inFlight = useRef(false);
  const confirm = useRef<ComponentRef<typeof Button>>(null);
  const action = actions[kind];
  const resolution = task?.resolution ?? detail.resolution;
  const enabled = Boolean(resolution?.[action.flag]);
  const source = detail.issue.sourceId;
  const knowledgeReplay = kind === 'verify' && resolution?.result?.impact === 'KNOWLEDGE';
  const sourceVerification = kind === 'verify' && resolution?.result?.impact === 'SOURCE_DATA';
  const external = !task && detail.knowledgeWorkflow?.currentStep === 'EXTERNAL_WAIT';
  const tracksProgress = !external && (kind === 'result' || kind === 'source');
  const lastResult = resolution?.result;
  const progress = task?.progress;
  const initialStage = task?.waitingExternal ? 'WAITING' : lastResult ? 'EFFECTIVE' : 'WORKING';
  const progressStage = Form.useWatch('progressStage', form) ?? initialStage;
  const isFollowingUp = tracksProgress && progressStage !== 'EFFECTIVE';
  const sourceRecheckMode = Form.useWatch('sourceRecheckMode', form);
  const needsReplay = knowledgeReplay || (sourceVerification && sourceRecheckMode === 'QUESTION');
  const [previousLink, setPreviousLink] = useState('');
  const rebuilding = Boolean(needsReplay && resolution?.canRebuildQuestion);
  const previousId = rebuilding ? previousRequest(previousLink, source) : undefined;
  const recheck = needsReplay ? (launched ?? resolution?.recheckRequestId ?? undefined) : undefined;
  const closing = kind === 'resolve' || kind === 'explain';
  const outcome = kind === 'resolve' ? 'RESOLVED' : 'CLOSED_OTHER';
  const confirmedExpected = kind === 'explain' && detail.knowledgeWorkflow?.route === 'EXPECTED';
  const path = `/feedback/issues/${detail.issue.id}`;
  const verified = resolution?.verification;
  const reviewingExisting =
    kind === 'knowledge' && !task && detail.knowledgeWorkflow?.currentStep === 'EXISTING';
  const failedBinding =
    reviewingExisting && verified?.decision === 'FAILED'
      ? lastResult?.knowledgeBindingId
      : undefined;
  const selectedBinding = Form.useWatch('bindingId', form);
  const checkingBinding = Boolean(reviewingExisting && selectedBinding && enabled);
  const retryEvidence = useQuery({
    queryKey: ['feedback-knowledge-retry', detail.issue.id, version, selectedBinding],
    queryFn: () =>
      api<{
        /** 所选版本上一次失败的实际结果，受限时为空。 */
        actual: string | null;
        /** 所选版本上一次失败的复验依据。 */
        dataBasis: string | null;
        /** 所选版本已使用且可回看的依据。 */
        usedEvidence: string[];
      } | null>(path + '/knowledge-results/' + selectedBinding + '/retry-evidence'),
    enabled: checkingBinding,
    retry: false,
  });
  const retryBlocked = checkingBinding && (retryEvidence.isFetching || !retryEvidence.isSuccess);
  const bindingFailure = checkingBinding ? retryEvidence.data : null;
  // 已通过的本轮复验提供结案所需的实际内容，直接进入回告核对。
  const closureFacts =
    kind === 'resolve' &&
    detail.knowledgeWorkflow?.currentStep === 'CLOSE' &&
    verified?.valid &&
    verified.dataBasis?.trim() &&
    (lastResult?.summary?.trim() || verified.actual?.trim())
      ? {
          conclusion: lastResult?.summary?.trim() || verified.actual?.trim(),
          basis: verified.dataBasis.trim(),
        }
      : undefined;
  const generatedPreview = useQuery({
    queryKey: ['feedback-closure-preview', detail.issue.id, version],
    queryFn: () => api<Preview>(path + '/closure-preview?' + queryString({ outcome })),
    enabled: Boolean(closureFacts && enabled && !editClosure),
    retry: false,
  });
  const preview =
    reviewedPreview ??
    (!editClosure && closureFacts && generatedPreview.data?.version === version
      ? { notice: generatedPreview.data, values: closureFacts }
      : undefined);
  const taskQuery = task ? `?task=${task.id}` : '';
  const impact = Form.useWatch('impact', form);
  const bindings = useQuery({
    queryKey: ['feedback-published-bindings', source],
    queryFn: () =>
      api<
        Page<{
          /** 可被关联的发布绑定编号。 */
          id: string;
          /** 该版本的文档标题。 */
          title: string;
          /** 版本对应的文档修订序号。 */
          revision: number;
          /** 当前版本能否用于问数。 */
          availability: string;
        }>
      >(`/knowledge/sources/${source}/bindings?pageSize=100`),
    enabled: kind === 'knowledge',
    retry: false,
  });
  const completed = useQuery({
    queryKey: ['feedback-recheck', recheck],
    queryFn: pollingRead<{
      /** 复验请求当前所处的执行阶段。 */
      state: string;
    }>('/query/requests/' + recheck),
    enabled: Boolean(recheck),
    retry: false,
    refetchInterval: ({ state }) => {
      // 待澄清仍会在后台到期，保持弹窗中的登记依据与实际问数状态同步。
      if (state.error) return false;
      if (state.data?.state === 'WAITING') return 3000;
      return isRunning(state.data?.state) ? 1500 : false;
    },
  });
  const replayState = completed.data?.state;
  const replayDelivered = replayState === 'RESULT_DELIVERED';
  const replayFinished =
    replayDelivered ||
    replayState === 'KNOWLEDGE_INSUFFICIENT' ||
    replayState === 'TECHNICAL_FAILURE' ||
    replayState === 'WAITING' ||
    replayState === 'WAIT_EXPIRED';
  // 待澄清和等待到期都可登记未通过，通过仍须有交付结果。
  const replayBlocked =
    needsReplay && (!replayFinished || (decision === 'PASSED' && !replayDelivered));

  const showingPreview = Boolean(preview);
  useEffect(() => {
    // 进入预览时，把键盘流程移到本次确认。
    if (showingPreview) confirm.current?.focus({ preventScroll: true });
  }, [showingPreview]);

  /**
   * 验证输入和状态，必要时先获取服务端纯预览。
   */
  async function submit(values: Values) {
    if (inFlight.current || stale || !enabled || (!uncertain && (retryBlocked || replayBlocked)))
      return;
    inFlight.current = true;
    setBusy(true);
    setError(null);
    try {
      if (closing && !preview && !uncertain) {
        const notice = await api<Preview>(
          path + '/closure-preview?' + queryString({ outcome, reason: values.reason }),
        );
        if (notice.version !== version) {
          setStale(true);
          return;
        }
        setPreview({ notice, values });
        return;
      }
      const { returnTarget, ...entered } = values;
      const [returnDocumentId, returnIndex] =
        values.decision === 'FAILED' && values.returnStep === 'DOCUMENT' && returnTarget
          ? returnTarget.split(':')
          : [];
      let body: object = preview
        ? {
            ...preview.values,
            outcome,
            expectedVersion: version,
            recipientId: preview.notice.recipientId,
            confirmedTemplate: preview.notice.template,
            confirmedRecipients: preview.notice.confirmation ?? undefined,
          }
        : {
            ...entered,
            progressStage: undefined,
            sourceRecheckMode: undefined,
            expectedVersion: version,
            ...(needsReplay ? { recheckRequestId: recheck } : {}),
            ...(returnDocumentId
              ? { returnDocumentId, returnChapterIndex: Number(returnIndex) }
              : {}),
            ...(kind === 'result' && impact !== 'QUERY_SAFETY'
              ? { regression: undefined, regressionPassed: undefined }
              : {}),
          };
      let target = path + '/' + action.path + taskQuery;
      // 按当前阶段构造独立入参，隐藏字段既不参加校验也不写入。
      if (tracksProgress && values.progressStage !== 'EFFECTIVE') {
        // 跟进只写实际工作、等待状态和下一步。
        target =
          kind === 'source'
            ? `${path}/tasks/${task?.id}/source-progress`
            : `${path}/technical-progress${taskQuery}`;
        body = {
          expectedVersion: version,
          waitingExternal: values.progressStage === 'WAITING',
          workDone: values.workDone,
          nextStep: values.nextStep,
        };
      } else if (kind === 'source') {
        // 源系统修正结果额外保存实际修正人。
        target = task ? `${path}/tasks/${task.id}/${action.path}` : path + '/' + action.path;
        body = {
          expectedVersion: version,
          repairer: values.repairer,
          summary: values.summary,
          checkMethod: values.checkMethod,
          reference: values.reference,
          effectiveConfirmed: values.effectiveConfirmed,
        };
      }
      const submittedPath = await send(target, body, action.permission);
      await refresh('saved');
      message.success(
        closing
          ? '已结案，回告已接收'
          : kind === 'verify'
            ? '已登记复验'
            : submittedPath.includes('/technical-progress') ||
                submittedPath.endsWith('/source-progress')
              ? '已保存进展'
              : '已提交处理结果',
      );
      close();
    } catch (failure) {
      if (failure instanceof ApiError) {
        setEditClosure(true);
        setPreview(undefined);
        if (failure.code === 409001) setStale(true);
        else setError(applyFormError(form, failure));
      } else {
        setError(failure instanceof Error ? failure.message : '操作暂时无法完成');
      }
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  /**
   * 请求无回包时沿用原命令，避免同一个按钮发起两轮真查询。
   */
  async function runRecheck() {
    if (inFlight.current || (rebuilding ? !previousId : !resolution?.canReplayQuestion)) return;
    inFlight.current = true;
    setBusy(true);
    setError(null);
    replayCommand.current ??= crypto.randomUUID();
    try {
      // 复验人只提供已完成的前轮，原追问及补充由服务端读取。
      const params = queryString({ task: task?.id, previousId });
      const accepted = await api<QueryAccepted>(path + '/rechecks' + (params ? '?' + params : ''), {
        method: 'POST',
        command: replayCommand.current,
      });
      setLaunched(accepted.id);
      replayCommand.current = undefined;
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '暂时无法发起问数复验');
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  /**
   * 另一个操作者已推进版本时，重读后由用户保留草稿继续办理。
   */
  async function reload() {
    setBusy(true);
    setError(null);
    try {
      const current = await refresh();
      if (current) {
        setVersion(current.version);
        setStale(false);
      } else setError('暂时无法读取当前事项');
    } finally {
      setBusy(false);
    }
  }

  /**
   * 退回确认前的输入或退出当前表单。
   */
  function cancel() {
    if (busy) return;
    if (preview && !uncertain) {
      setEditClosure(true);
      setPreview(undefined);
      form.setFieldsValue(preview.values);
      requestAnimationFrame(() => form.scrollToField('conclusion', { focus: true }));
    } else close();
  }

  return (
    <Modal
      centered
      open
      rootClassName="feedback-dialog-root"
      width={knowledgeReplay || closing ? 560 : 640}
      className="operation-dialog feedback-reference-dialog"
      mask={{ closable: false }}
      closable={!busy}
      title={
        preview
          ? '核对结案与回告'
          : (knowledgeReplay
              ? '用原问题复验'
              : sourceVerification
                ? '登记只读复验'
                : action.title) + (task ? ` · 任务 #${task.id}` : '')
      }
      onCancel={cancel}
      footer={[
        <Button key="cancel" disabled={busy} onClick={cancel}>
          {preview && !uncertain ? '返回修改' : '取消'}
        </Button>,
        <Button
          key="confirm"
          type="primary"
          ref={confirm}
          loading={busy}
          disabled={stale || !enabled || (!uncertain && (retryBlocked || replayBlocked))}
          onClick={() => {
            if (uncertain || preview) void submit(preview?.values ?? {});
            else form.submit();
          }}
        >
          {uncertain
            ? '核对并重试'
            : preview
              ? '结案并确认回告'
              : closing
                ? '核对结案与回告'
                : knowledgeReplay || sourceVerification
                  ? '登记复验结论'
                  : tracksProgress
                    ? isFollowingUp
                      ? '保存进展'
                      : '提交处理结果'
                    : action.title}
        </Button>,
      ]}
    >
      {/* 提交冲突与一般失败各自给可执行的处理入口。 */}
      {stale && (
        <Alert
          className="form-alert"
          type="warning"
          showIcon
          title="事项已更新"
          action={
            <Button size="small" loading={busy} onClick={() => void reload()}>
              读取最新版本
            </Button>
          }
        />
      )}
      {!enabled && (
        <Alert className="form-alert" type="warning" showIcon title="当前事项已无法执行此操作" />
      )}
      {error && <Alert className="form-alert" type="error" showIcon title={error} />}
      {needsReplay && (
        <section aria-label="复验依据">
          {(detail.question?.question || resolution?.result?.summary) && (
            <dl className="feedback-publication-facts">
              {detail.question?.question && (
                <div>
                  <dt>原问题</dt>
                  <dd>{detail.question.question}</dd>
                </div>
              )}
              {resolution?.result?.summary && (
                <div>
                  <dt>生效依据</dt>
                  <dd>{resolution.result.summary}</dd>
                </div>
              )}
            </dl>
          )}
          <div className="feedback-recheck-controls">
            {rebuilding && (
              <>
                {/* 不展示其他账号的对话，只定位复验人已核对的同源前轮。 */}
                <span>原问依赖前文，请在同一会话重建原范围。</span>
                <Link target="_blank" rel="noreferrer" to={'/query?' + queryString({ source })}>
                  重建前文
                </Link>
                <Input
                  aria-label="本人前轮问数链接"
                  placeholder="粘贴本人重建的最后一轮问数链接"
                  value={previousLink}
                  disabled={
                    busy ||
                    uncertain ||
                    Boolean(recheck && !completed.isError && isRunning(replayState))
                  }
                  status={previousLink && !previousId ? 'error' : undefined}
                  onChange={(event) => {
                    // 改选前轮后不能以旧复验的状态登记通过，已填证据仍保留。
                    setPreviousLink(event.target.value);
                    setLaunched('');
                    replayCommand.current = undefined;
                    setError(null);
                  }}
                />
                {previousLink && !previousId && (
                  <span role="alert">请输入本站同一数据源的问数链接</span>
                )}
              </>
            )}
            <Button
              loading={busy}
              disabled={
                (rebuilding ? !previousId : !resolution?.canReplayQuestion) ||
                Boolean(recheck && !completed.isError && isRunning(replayState))
              }
              onClick={() => void runRecheck()}
            >
              {rebuilding
                ? '接续原追问'
                : recheck
                  ? '重新问数'
                  : sourceVerification
                    ? '发起只读问数'
                    : '发起问数'}
            </Button>
            {recheck && (
              <Link
                target="_blank"
                rel="noreferrer"
                to={`/query?source=${source}&request=${recheck}`}
              >
                查看本次回答
              </Link>
            )}
            {/* 回到复验界面可直接看到当前问数是否还在运行。 */}
            {recheck && (
              <span className="feedback-meta">
                {!completed.isError && isRunning(replayState) ? (
                  <LoadingStatus>问数处理中</LoadingStatus>
                ) : (
                  <span role="status">
                    {replayDelivered
                      ? '已返回结果'
                      : replayState === 'WAITING'
                        ? '待澄清'
                        : replayState === 'WAIT_EXPIRED'
                          ? '澄清已到期'
                          : '问数未完成'}
                  </span>
                )}
              </span>
            )}
            {!resolution?.canReplayQuestion && !rebuilding && (
              <Alert type="warning" showIcon title="原问题条件或复验权限不可用" />
            )}
          </div>
        </section>
      )}
      {preview && (
        <Descriptions
          size="small"
          column={1}
          items={[
            { key: 'state', label: '结案状态', children: statusLabels[outcome] },
            ...(preview.notice.recipients?.length
              ? preview.notice.recipients.map((recipient) => ({
                  key: recipient.recipientId,
                  label: recipient.recipientName,
                  children: recipient.message,
                }))
              : [
                  { key: 'recipient', label: '接收人', children: preview.notice.recipientName },
                  { key: 'notice', label: '产品内回告', children: preview.notice.message },
                ]),
            {
              key: 'basis',
              label: '结案依据',
              children: <span className="feedback-text">{preview.values.basis}</span>,
            },
          ]}
        />
      )}
      {closureFacts && !preview && !editClosure && generatedPreview.isFetching && (
        <LoadingStatus>正在核对回告范围</LoadingStatus>
      )}
      <Form<Values>
        form={form}
        layout="vertical"
        scrollToFirstError={{ focus: true }}
        hidden={
          Boolean(preview) ||
          Boolean(closureFacts && !editClosure && generatedPreview.isFetching) ||
          Boolean(knowledgeReplay && !replayFinished)
        }
        disabled={busy || uncertain || !enabled}
        initialValues={
          tracksProgress
            ? {
                progressStage: initialStage,
                workDone: progress?.workDone ?? undefined,
                nextStep: progress?.nextStep ?? undefined,
                impact: kind === 'result' ? lastResult?.impact : undefined,
                repairer: lastResult?.sourceRepairer ?? undefined,
                summary: lastResult?.summary ?? undefined,
                checkMethod: lastResult?.checkMethod ?? undefined,
                reference: lastResult?.reference ?? undefined,
                regression: lastResult?.regression ?? undefined,
              }
            : sourceVerification
              ? { sourceRecheckMode: 'MANUAL' }
              : confirmedExpected
                ? { reason: 'DEFINITION_CONFIRMED' }
                : failedBinding
                  ? { bindingId: failedBinding }
                  : closureFacts
        }
        onFinish={(values) => void submit(values)}
      >
        {/* 进展决定当前只能保存跟进，还是已具备提交修复结果的条件。 */}
        {tracksProgress && (
          <Form.Item name="progressStage" label="目前进展" rules={[{ required: true }]}>
            <Segmented
              className="feedback-progress-stages"
              name="feedback-progress-stage"
              aria-label="目前进展"
              tabIndex={-1}
              classNames={{ item: 'feedback-progress-stage' }}
              options={[
                { value: 'WORKING', label: '排查跟进' },
                {
                  value: 'WAITING',
                  label: kind === 'source' ? '等待修正或同步' : '等待修复生效',
                },
                { value: 'EFFECTIVE', label: kind === 'source' ? '已修正并生效' : '已修复并生效' },
              ]}
            />
          </Form.Item>
        )}
        {/* 改回跟进时提醒当前待验证结果将被撤回。 */}
        {tracksProgress && isFollowingUp && (
          <>
            {resolution?.result && (
              <Alert type="warning" showIcon title="改为跟进会撤回当前待验证结果" />
            )}
            <TextField name="workDone" label="已做工作" />
            <TextField name="nextStep" label="下一步安排" />
          </>
        )}
        {/* 提交修复确认生效，查询安全影响需要对应真实回归。 */}
        {kind === 'result' && !isFollowingUp && (
          <>
            <Form.Item
              name="impact"
              label="修复影响范围"
              rules={[{ required: true, message: '请选择影响范围' }]}
            >
              <Select
                virtual={false}
                options={Object.entries(impactLabels)
                  .filter(([value]) => value !== 'KNOWLEDGE' && value !== 'SOURCE_DATA')
                  .map(([value, label]) => ({ value, label }))}
              />
            </Form.Item>
            <TextField name="summary" label="修正说明" />
            <TextField name="checkMethod" label="复查方式与结果" />
            <TextField name="reference" label="相关处理记录" optional max={500} />
            {impact === 'QUERY_SAFETY' && (
              <>
                <TextField name="regression" label="相关场景测试结果" />
                <Form.Item
                  name="regressionPassed"
                  valuePropName="checked"
                  rules={[
                    {
                      validator: async (_, value) => {
                        if (!value) throw new Error('请确认相关场景测试已通过');
                      },
                    },
                  ]}
                >
                  <Checkbox>已核对原问题和受限场景，测试均通过</Checkbox>
                </Form.Item>
              </>
            )}
            <Form.Item
              name="effectiveConfirmed"
              valuePropName="checked"
              rules={[
                {
                  validator: async (_, value) => {
                    if (!value) throw new Error('请确认修复已生效');
                  },
                },
              ]}
            >
              <Checkbox>已确认本次修复生效</Checkbox>
            </Form.Item>
          </>
        )}
        {/* 源系统实际修正信息只用于生效后的结果记录。 */}
        {kind === 'source' && progressStage === 'EFFECTIVE' && (
          <>
            <TextField name="repairer" label="实际修正人或团队" max={120} />
            <TextField name="summary" label="修正的数据范围与内容" />
            <TextField name="checkMethod" label="只读复查方式与实际结果" />
            <TextField name="reference" label="相关处理记录" max={500} optional />
            <Form.Item
              name="effectiveConfirmed"
              valuePropName="checked"
              rules={[
                {
                  validator: async (_, value) => {
                    // 未生效的修正应继续保存为跟进。
                    if (!value) throw new Error('请确认修正及必要同步已经生效');
                  },
                },
              ]}
            >
              <Checkbox>已确认源系统修正及必要同步已生效</Checkbox>
            </Form.Item>
          </>
        )}
        {kind === 'knowledge' && (
          <>
            <Form.Item
              name="bindingId"
              label="已发布版本"
              rules={[{ required: true, message: '请选择已发布版本' }]}
            >
              <Select
                showSearch={{ searchIcon: selectSearchIcon, optionFilterProp: 'label' }}
                loading={bindings.isPending}
                onChange={() => {
                  // 复验依据只用于当前版本，改选版本时重新核对。
                  if (reviewingExisting) {
                    form.setFieldValue('checkMethod', undefined);
                  }
                }}
                options={bindings.data?.items
                  .filter((binding) => binding.availability === 'AVAILABLE')
                  .map(({ id, title, revision }) => ({
                    value: id,
                    label: `${title} · r${revision}`,
                  }))}
                notFoundContent={bindings.isError ? '版本读取失败' : '暂无可用发布版本'}
              />
            </Form.Item>
            {/* 同一发布曾复验失败时，把已有证据与本次新输入放在一起核对。 */}
            {checkingBinding && retryEvidence.isFetching && (
              <LoadingStatus>正在核对所选版本的复验记录</LoadingStatus>
            )}
            {checkingBinding && retryEvidence.isError && (
              <Alert
                type="warning"
                title="复验记录暂时无法读取"
                action={
                  <Button size="small" onClick={() => void retryEvidence.refetch()}>
                    重新读取
                  </Button>
                }
              />
            )}
            {bindingFailure && (
              <dl className="feedback-publication-facts">
                <div>
                  <dt>上次未通过</dt>
                  <dd>{bindingFailure.actual ?? '复验结论当前不可见'}</dd>
                </div>
                {bindingFailure.dataBasis && (
                  <div>
                    <dt>上次复验依据</dt>
                    <dd>{bindingFailure.dataBasis}</dd>
                  </div>
                )}
              </dl>
            )}
            <TextField name="summary" label="补齐的知识" />
            {bindingFailure ? (
              <Form.Item
                name="checkMethod"
                label="新的复验依据"
                rules={[
                  { required: true, whitespace: true, message: '请填写新的复验依据' },
                  {
                    validator: async (_, value: string | undefined) => {
                      // 使用与服务端一致的空白归并，避免将相同依据作为新条件。
                      const normalized = value?.trim().replace(/\s+/g, ' ');
                      if (
                        normalized &&
                        bindingFailure.usedEvidence.some(
                          (previous) => previous.trim().replace(/\s+/g, ' ') === normalized,
                        )
                      ) {
                        throw new Error('这份依据已经用于本版本复验，请填写有变化的条件或新证据');
                      }
                    },
                  },
                ]}
              >
                <Input.TextArea rows={3} maxLength={1000} />
              </Form.Item>
            ) : (
              <TextField name="checkMethod" label="原问题的覆盖依据" />
            )}
          </>
        )}
        {/* 复验是本人实际登记，使用该登录身份的真实来源权限。 */}
        {kind === 'verify' && (
          <>
            {/* 源数据复验可登记代表性案例，也可关联本人实际执行的问数。 */}
            {sourceVerification && (
              <Form.Item name="sourceRecheckMode" label="复验方式">
                <Select
                  virtual={false}
                  options={[
                    { value: 'MANUAL', label: '人工只读核对' },
                    {
                      value: 'QUESTION',
                      label: '用原问题只读复验',
                      disabled: !resolution?.canReplayQuestion && !resolution?.canRebuildQuestion,
                    },
                  ]}
                />
              </Form.Item>
            )}
            <Form.Item
              name="decision"
              label="复验结论"
              rules={[{ required: true, message: '请选择复验结论' }]}
            >
              <Radio.Group
                aria-label="复验结论"
                options={[
                  { value: 'PASSED', label: '通过', disabled: needsReplay && !replayDelivered },
                  { value: 'FAILED', label: '未通过' },
                ]}
              />
            </Form.Item>
            {!task && knowledgeRoute && decision === 'FAILED' && (
              <Form.Item name="returnStep" label="退回环节" rules={[{ required: true }]}>
                <Select
                  options={[
                    ...(knowledgeRoute === 'GOVERNANCE'
                      ? [{ value: 'GOVERNANCE', label: '修正治理' }]
                      : []),
                    { value: 'DOCUMENT', label: '更新知识章节' },
                  ]}
                />
              </Form.Item>
            )}
            {!task &&
              decision === 'FAILED' &&
              returnStep === 'DOCUMENT' &&
              (detail.knowledgeWorkflow?.chapters?.length ?? 0) > 0 && (
                <Form.Item name="returnTarget" label="返工章节" rules={[{ required: true }]}>
                  <Select
                    options={detail.knowledgeWorkflow?.chapters?.map((item) => ({
                      value: item.documentId + ':' + item.chapterIndex,
                      label: item.title + ' · ' + item.sectionTitle,
                    }))}
                  />
                </Form.Item>
              )}
            {/* 原问状态可登记时先选结论，再展开所需的复验依据。 */}
            {(!knowledgeReplay || decision) && (
              <div className={knowledgeReplay ? 'feedback-verification-fields' : undefined}>
                <TextField name="testScope" label="复验场景" />
                <TextField name="expected" label="期望结果" max={500} />
                <TextField name="actual" label="实际结果" />
                <TextField name="dataBasis" label="数据与复验依据" />
              </div>
            )}
          </>
        )}
        {/* 说明结案需要明确原因，所有自由文本只在后台保存。 */}
        {closing && (
          <>
            {kind === 'explain' && (
              <Form.Item
                name="reason"
                label="结案原因"
                rules={[{ required: true, message: '请选择结案原因' }]}
              >
                <Select
                  virtual={false}
                  disabled={confirmedExpected}
                  options={
                    confirmedExpected
                      ? [
                          {
                            value: 'DEFINITION_CONFIRMED',
                            label: closeReasons.DEFINITION_CONFIRMED,
                          },
                        ]
                      : Object.entries(closeReasons).map(([value, label]) => ({ value, label }))
                  }
                />
              </Form.Item>
            )}
            <TextField name="conclusion" label="结案结论" />
            <TextField name="basis" label="结案依据" />
          </>
        )}
      </Form>
    </Modal>
  );
}
