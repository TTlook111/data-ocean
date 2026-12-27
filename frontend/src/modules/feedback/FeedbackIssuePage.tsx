import { Alert, Button, Descriptions, Empty, Modal, Space, Table, Tabs } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useContext, useEffect, useRef, useState, type CSSProperties } from 'react';
import { Link, useLocation, useNavigate, useParams } from 'react-router';
import { workspaceParent } from '../../app/workspaceParent';
import { pollingRead } from '../../shared/polling';
import { displayTime, ReadState, Status } from '../../shared/Records';
import { SessionContext } from '../../shared/session';
import { FeedbackActionDialog, type FeedbackAction } from './FeedbackActionDialog';
import { FeedbackLifecycleDialog, type LifecycleAction } from './FeedbackLifecycleDialog';
import { feedbackQueueReturnKey, type FeedbackQueueChange } from './feedbackQueueReturn';
import {
  FeedbackResolutionDialog,
  impactLabels,
  type ResolutionAction,
} from './FeedbackResolutionDialog';
import {
  closeReasons,
  directions,
  followUpActions,
  isSupplementPending,
  originLabels,
  statusLabels,
  type Activity,
  type FeedbackTask,
  type IssueDetail,
  type QueryIncident,
} from './types';
import './feedback.css';
import { FeedbackKnowledgeWorkflow } from './FeedbackKnowledgeWorkflow';
import { workState, workStatus, type FeedbackTaskEntry } from './FeedbackWorkPanel';

/** 处理与回告分别显示事实名称，旧记录继续按原动作读取。 */
const activityLabels: Record<Activity['action'], string> = {
  ASSIGNED: '分派事项',
  STEP_ASSIGNED: '分派环节',
  STEP_COMPLETED: '完成环节',
  STEP_REOPENED: '撤回章节确认',
  CHECK_ASSIGNED: '安排补充核查',
  CHECK_SUBMITTED: '提交补充核查',
  CHECK_CANCELLED: '取消补充核查',
  REVIEWED: '记录核查',
  RESULT_SUBMITTED: '提交处理结果',
  VERIFIED: '人工复验通过',
  RECHECK_FAILED: '人工复验未通过',
  CLOSED: '办理结案',
  TASK_ADDED: '新增处理任务',
  TASK_ASSIGNED: '重新分派任务',
  TASK_REVIEWED: '记录任务核查',
  TASK_NO_CHANGE: '确认无需变更',
  TASK_CANCELLED: '取消任务',
  TASK_RESTORED: '恢复办理',
  SOURCE_FOLLOW_UP: '记录源数据跟进',
  SOURCE_WAITING: '等待源系统修正或同步',
  TECHNICAL_FOLLOW_UP: '记录技术跟进',
  TECHNICAL_WAITING: '等待修复生效',
  SUPPLEMENT_ASKED: '请求用户补充',
  SUPPLEMENT_ADDED: '收到用户补充',
  SUPPLEMENT_ENDED: '处置补充请求',
  MERGED: '合并到主事项',
  MEMBER_ADDED: '接收重复事项',
  UNMERGED: '纠正合并',
  MEMBER_REMOVED: '解除原事项关联',
  REOPENED: '重开事项',
};

/** 记录正文在不同操作中有不同来源，按当时保存的业务含义标注。 */
const activityNoteLabels: Record<Activity['action'], string> = {
  ASSIGNED: '分派依据',
  STEP_ASSIGNED: '环节分派',
  STEP_COMPLETED: '环节确认',
  STEP_REOPENED: '待重新核对的章节',
  CHECK_ASSIGNED: '补充核查范围',
  CHECK_SUBMITTED: '核查结论',
  CHECK_CANCELLED: '取消原因',
  REVIEWED: '核查依据',
  RESULT_SUBMITTED: '处理说明',
  VERIFIED: '实际结果',
  RECHECK_FAILED: '实际结果',
  CLOSED: '结案依据',
  TASK_ADDED: '任务范围',
  TASK_ASSIGNED: '转派依据',
  TASK_REVIEWED: '核查依据',
  TASK_NO_CHANGE: '退出依据',
  TASK_CANCELLED: '取消依据',
  TASK_RESTORED: '恢复依据',
  SOURCE_FOLLOW_UP: '已做工作',
  SOURCE_WAITING: '已做工作',
  TECHNICAL_FOLLOW_UP: '已做工作',
  TECHNICAL_WAITING: '已做工作',
  SUPPLEMENT_ASKED: '补充请求',
  SUPPLEMENT_ADDED: '接收结果',
  SUPPLEMENT_ENDED: '处置结果',
  MERGED: '合并依据',
  MEMBER_ADDED: '合并依据',
  UNMERGED: '纠正依据',
  MEMBER_REMOVED: '纠正依据',
  REOPENED: '重开依据',
};

/**
 * 页面以主事项或确切的任务编号打开处理弹窗。
 */
type WorkAction = {
  /** 当前待办理的操作类型。 */
  kind: FeedbackAction | ResolutionAction;
  /** 指定任务的编号，主线操作时可省略。 */
  taskId?: number;
};

/**
 * 任务独立呈现进度，主事项状态仍用于整体复验和结案。
 */
const taskStatusLabels: Record<FeedbackTask['status'], string> = {
  IN_PROGRESS: '在办',
  SUBMITTED: '已提交',
  NO_CHANGE: '无需变更',
  CANCELLED: '已取消',
};

const noticeLabels: Record<string, string> = {
  QUEUED: '待投递',
  DELIVERED: '已投递',
  RESTRICTED: '已投递受限提示',
  SUPPRESSED: '接收账号不可用',
};

/**
 * 操作、时间和办理字段按各自层级呈现，受限正文由服务端省略。
 */
function IssueHistory({
  detail,
  search,
}: {
  /** 提供核查、分派和办理记录的事项详情。 */
  detail: IssueDetail;
  /** 关联事项只继承队列条件，不带原事项的页签和办理回执。 */
  search: string;
}) {
  const notice = detail.resolution?.notice;
  const rounds = detail.lifecycle?.noticeRounds ?? [];
  const showRounds =
    rounds.length > 1 || rounds.some((round) => round.total > 1) || (!notice && rounds.length > 0);
  const [selectedRecord, selectRecord] = useState<Activity>();
  const [columns, setColumns] = useState(4);
  const track = useRef<HTMLDivElement>(null);
  const entry = detail.activities.find(
    (item) =>
      item.version === selectedRecord?.version &&
      item.action === selectedRecord?.action &&
      item.taskId === selectedRecord?.taskId &&
      item.completionRound === selectedRecord?.completionRound,
  );
  const chronological = [...detail.activities].reverse();
  const rows = Array.from({ length: Math.ceil(chronological.length / columns) }, (_, index) =>
    chronological.slice(index * columns, (index + 1) * columns),
  );

  useEffect(() => {
    // 缩放后从当前正文宽度计算节点数，保持换行后的顺序。
    const element = track.current;
    if (!element || typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(([measurement]) => {
      setColumns(Math.max(1, Math.min(4, Math.floor((measurement.contentRect.width + 32) / 218))));
    });
    observer.observe(element);
    return () => observer.disconnect();
  }, []);

  return (
    <section className="feedback-history" aria-label="处理记录">
      <header className="feedback-history-top">
        <h3>处理记录</h3>
        <aside className="feedback-history-notice" aria-label="回告原提问人">
          <div className="feedback-history-notice-title">
            <h4>回告原提问人</h4>
            <span className="feedback-notice-badge" data-delivered={notice?.state === 'DELIVERED'}>
              {notice?.state === 'DELIVERED' ? '已回告' : '待回告'}
            </span>
          </div>
          {notice && !showRounds && (
            <div className="feedback-notice-summary" role="status">
              <strong>回告状态</strong>
              <span>{noticeLabels[notice.state]}</span>
              {notice.readAt && (
                <time dateTime={notice.readAt}>已读 {displayTime(notice.readAt)}</time>
              )}
            </div>
          )}
          {showRounds && (
            <section className="feedback-notice-summary" aria-label="按轮次查看回告">
              {rounds.map((round) => (
                <div key={round.round}>
                  <strong>第 {round.round} 轮回告</strong>
                  <span>
                    送达 {round.delivered}/{round.total}，已读 {round.readCount}
                  </span>
                  {round.pending > 0 && <span>待投递 {round.pending}</span>}
                  {round.restricted > 0 && <span>受限 {round.restricted}</span>}
                  {round.suppressed > 0 && <span>无法投递 {round.suppressed}</span>}
                </div>
              ))}
            </section>
          )}
        </aside>
      </header>
      <div
        ref={track}
        className="feedback-record-track"
        style={{ '--feedback-record-columns': columns } as CSSProperties}
      >
        {rows.map((row, index) => (
          <ol
            key={index}
            className={index % 2 ? 'feedback-record-row is-reverse' : 'feedback-record-row'}
            aria-label={index === 0 ? '操作记录' : undefined}
          >
            {row.map((item, offset) => (
              <li key={index * columns + offset}>
                <button
                  type="button"
                  aria-haspopup="dialog"
                  aria-label={[
                    activityLabels[item.action],
                    item.taskId != null && '任务 #' + item.taskId,
                    item.completionRound && '第 ' + item.completionRound + ' 轮',
                    displayTime(item.occurredAt),
                  ]
                    .filter(Boolean)
                    .join(' · ')}
                  onClick={() => selectRecord(item)}
                  className={
                    item === detail.activities[0]
                      ? 'feedback-record-node is-latest'
                      : 'feedback-record-node'
                  }
                >
                  <time dateTime={item.occurredAt}>
                    {displayTime(item.occurredAt).replaceAll('-', '/')}
                  </time>
                  <strong>
                    {activityLabels[item.action]}
                    {item.taskId != null && ' · 任务 #' + item.taskId}
                  </strong>
                  <span>
                    {item.completionRound ? '第 ' + item.completionRound + ' 轮' : '事项记录'}
                  </span>
                </button>
              </li>
            ))}
          </ol>
        ))}
        {!rows.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无处理记录" />}
      </div>
      {entry && (
        <Modal
          open
          centered
          rootClassName="feedback-dialog-root"
          width={600}
          className="feedback-reference-dialog"
          title="处理记录详情"
          onCancel={() => selectRecord(undefined)}
          footer={<Button onClick={() => selectRecord(undefined)}>关闭</Button>}
        >
          <header className="feedback-history-heading">
            <strong>{activityLabels[entry.action]}</strong>
            <time dateTime={entry.occurredAt}>{displayTime(entry.occurredAt)}</time>
          </header>
          <dl className="feedback-history-fields">
            <div>
              <dt>操作人</dt>
              <dd>{entry.actor}</dd>
            </div>
            {entry.assignee && (
              <div>
                <dt>负责人</dt>
                <dd>{entry.assignee}</dd>
              </div>
            )}
            {entry.relatedIssueId && (
              <div>
                <dt>关联事项</dt>
                <dd>
                  <Link to={`/feedback/${entry.relatedIssueId}${search}`}>
                    #{entry.relatedIssueId}
                  </Link>
                </dd>
              </div>
            )}
            {entry.note && (
              <div>
                <dt>{activityNoteLabels[entry.action]}</dt>
                <dd className="feedback-text">{entry.note}</dd>
              </div>
            )}
            {/* 任务退出保留当时的影响判断与跟进安排。 */}
            {entry.rootCause && (
              <div>
                <dt>
                  {entry.action === 'TASK_REVIEWED' || entry.action === 'REVIEWED'
                    ? '核实根因'
                    : followUpActions.has(entry.action)
                      ? '下一步安排'
                      : '剩余影响及安排'}
                </dt>
                <dd className="feedback-text">{entry.rootCause}</dd>
              </div>
            )}
            {/* 各轮次回显当时的结案分类，后续重开不会覆盖。 */}
            {entry.closureCode && (
              <div>
                <dt>结案结果</dt>
                <dd>
                  {entry.closureCode === 'RESOLVED'
                    ? statusLabels.RESOLVED
                    : closeReasons[entry.closureCode]}
                </dd>
              </div>
            )}
            {entry.conclusion && (
              <div>
                <dt>结案结论</dt>
                <dd className="feedback-text">{entry.conclusion}</dd>
              </div>
            )}
          </dl>
        </Modal>
      )}
    </section>
  );
}

/**
 * 在处理详情显示原问题补充、主从关系和可用的人工动作。
 */
function LifecyclePanel({
  detail,
  search,
  onAction,
}: {
  /** 当前反馈的主从关系和补充记录。 */
  detail: IssueDetail;
  /** 进入关联事项后保留的查询参数。 */
  search: string;
  /** 发起当前账号可执行的生命周期操作。 */
  onAction: (action: LifecycleAction, supplementId?: string) => void;
}) {
  const lifecycle = detail.lifecycle;
  if (!lifecycle) return null;
  return (
    <>
      {/* 关系只提供原事项入口，原始证据由各详情独立核权。 */}
      {(lifecycle.mainIssueId || lifecycle.memberIssueIds.length > 0) && (
        <section className="feedback-work-section" aria-label="合并关联">
          <h3>合并关联</h3>
          {lifecycle.mainIssueId && (
            <Link to={`/feedback/${lifecycle.mainIssueId}${search}`}>
              查看主事项 #{lifecycle.mainIssueId}
            </Link>
          )}
          <Space wrap>
            {lifecycle.memberIssueIds.map((id) => (
              <Link key={id} to={`/feedback/${id}${search}`}>
                原事项 #{id}
              </Link>
            ))}
          </Space>
        </section>
      )}
      {/* 组内补充分条展示，负责人可以结束仍待回复的请求。 */}
      {lifecycle.supplements.length > 0 && (
        <section className="feedback-work-section" aria-label="用户补充">
          <h3>用户补充</h3>
          <ul className="feedback-entries">
            {lifecycle.supplements.map((item) => {
              // 实际回复和人工处置分别标注，未办结请求仍显示等待。
              const status =
                item.disposition === 'WITHDRAWN'
                  ? '已撤回补充请求'
                  : item.disposition === 'UNAVAILABLE'
                    ? '无法取得补充'
                    : item.answeredAt
                      ? '已收到补充'
                      : '等待用户补充';
              const eventAt = item.disposedAt ?? item.answeredAt ?? item.requestedAt;
              return (
                <li key={item.id}>
                  <div className="feedback-task-heading">
                    <div>
                      <strong>{status}</strong>
                      <span className="feedback-meta"> · 原事项 #{item.issueId}</span>
                    </div>
                    {lifecycle.canDisposeSupplement && isSupplementPending(item) && (
                      <Button onClick={() => onAction('dispose-supplement', item.id)}>
                        处置补充请求
                      </Button>
                    )}
                  </div>
                  {item.prompt && <div className="feedback-text">{item.prompt}</div>}
                  {item.answer && <div className="feedback-text">{item.answer}</div>}
                  {item.dispositionReason && (
                    <div className="feedback-text">处置原因：{item.dispositionReason}</div>
                  )}
                  <time dateTime={eventAt}>{displayTime(eventAt)}</time>
                </li>
              );
            })}
          </ul>
        </section>
      )}
      {lifecycle.canUnmerge && <Button onClick={() => onAction('unmerge')}>纠正合并</Button>}
    </>
  );
}

/**
 * 对外显示人工复验实际状态，正文为空时保留分步操作事实。
 */
function ResolutionDetails({
  detail,
  task,
}: {
  /** 主事项的处理与复验依据。 */
  detail: IssueDetail;
  /** 单独回看的任务及其结论。 */
  task?: FeedbackTask;
}) {
  const resolution = task?.resolution ?? detail.resolution;
  const record = resolution?.result;
  const checked = resolution?.verification;
  return (
    <>
      {record && (
        <section className="feedback-work-section" aria-label="处理结果">
          <h3>处理结果</h3>
          <Descriptions
            size="small"
            column={1}
            items={[
              ...(record.knowledgeBindingId
                ? [
                    {
                      key: 'binding',
                      label: '正式发布版本',
                      children: (
                        <Link
                          to={`/releases/versions/${record.knowledgeBindingId}?source=${detail.issue.sourceId}`}
                        >
                          查看版本
                        </Link>
                      ),
                    },
                  ]
                : [
                    { key: 'impact', label: '修复影响范围', children: impactLabels[record.impact] },
                  ]),
              {
                key: 'summary',
                label:
                  record.impact === 'KNOWLEDGE'
                    ? '补齐的知识'
                    : record.impact === 'SOURCE_DATA'
                      ? '修正的数据范围与内容'
                      : '修正说明',
                children: <span className="feedback-text">{record.summary ?? '受限'}</span>,
              },
              ...(record.impact === 'SOURCE_DATA'
                ? [
                    {
                      key: 'repairer',
                      label: '实际修正人或团队',
                      children: (
                        <span className="feedback-text">{record.sourceRepairer ?? '受限'}</span>
                      ),
                    },
                  ]
                : []),
              {
                key: 'check',
                label:
                  record.impact === 'KNOWLEDGE'
                    ? '原问题的覆盖依据'
                    : record.impact === 'SOURCE_DATA'
                      ? '只读复查方式与实际结果'
                      : '复查方式与结果',
                children: <span className="feedback-text">{record.checkMethod ?? '受限'}</span>,
              },
              ...(record.reference
                ? [{ key: 'reference', label: '相关处理记录', children: record.reference }]
                : []),
              ...(record.regression
                ? [{ key: 'regression', label: '相关场景测试', children: record.regression }]
                : []),
              { key: 'time', label: '提交时间', children: displayTime(record.submittedAt) },
            ]}
          />
        </section>
      )}
      {checked && (
        <section className="feedback-work-section" aria-label="人工复验">
          <h3>人工复验</h3>
          {detail.issue.status === 'PENDING_VERIFICATION' && !checked.valid && (
            <Alert type="warning" showIcon title="复验条件已变化，请重新登记" />
          )}
          <Descriptions
            size="small"
            column={1}
            items={[
              {
                key: 'decision',
                label: '复验结论',
                children: checked.decision === 'PASSED' ? '通过' : '未通过',
              },
              ...(record?.impact === 'SOURCE_DATA'
                ? [
                    {
                      key: 'method',
                      label: '复验方式',
                      children: checked.questionReplay ? '原问题只读问数' : '人工只读核对',
                    },
                  ]
                : []),
              { key: 'scope', label: '复验场景', children: checked.testScope ?? '受限' },
              { key: 'expected', label: '期望结果', children: checked.expected ?? '受限' },
              {
                key: 'actual',
                label: '实际结果',
                children: <span className="feedback-text">{checked.actual ?? '受限'}</span>,
              },
              {
                key: 'basis',
                label: '数据与复验依据',
                children: <span className="feedback-text">{checked.dataBasis ?? '受限'}</span>,
              },
              ...(checked.recheckRequestId
                ? [
                    {
                      key: 'request',
                      label: '问数复验',
                      children: (
                        <Link
                          to={`/query?source=${detail.issue.sourceId}&request=${checked.recheckRequestId}`}
                        >
                          查看复验回答
                        </Link>
                      ),
                    },
                  ]
                : []),
            ]}
          />
        </section>
      )}
    </>
  );
}

/**
 * 关联修复直接进入原型的统一任务表，处理内容随任务选择切换。
 */
function repairEntries(
  detail: IssueDetail,
  onAction: (action: WorkAction) => void,
): FeedbackTaskEntry[] {
  const paused =
    detail.knowledgeWorkflow?.route === 'UNLOCATED' || detail.issue.status === 'PENDING_SUPPLEMENT';
  return (detail.tasks ?? []).map((task) => {
    // 每个任务只展示当前账号可用的动作。
    const resolution = task.resolution;
    const progress = task.progress;
    const processLabel = resolution.result
      ? '修订处理结果'
      : progress
        ? '更新进展'
        : '记录处理进展';
    const actions: {
      /** 对应的反馈办理动作。 */
      kind: WorkAction['kind'];
      /** 操作菜单显示的名称。 */
      label: string;
    }[] = [
      ...(resolution.canSaveSourceData ? [{ kind: 'source' as const, label: processLabel }] : []),
      ...(resolution.canSubmitResult ? [{ kind: 'result' as const, label: processLabel }] : []),
      ...(task.canReview ? [{ kind: 'review' as const, label: '记录核查' }] : []),
      ...(resolution.canSubmitKnowledge
        ? [
            {
              kind: 'knowledge' as const,
              label: task.status === 'SUBMITTED' ? '修订治理结果' : '提交治理结果',
            },
          ]
        : []),
      ...(resolution.canVerify
        ? [
            {
              kind: 'verify' as const,
              label:
                task.direction === 'KNOWLEDGE'
                  ? '用原问题复验'
                  : task.direction === 'SOURCE_DATA'
                    ? '登记只读复验'
                    : '登记人工复验',
            },
          ]
        : []),
      ...(task.canAssign
        ? [
            {
              kind: 'assign-task' as const,
              label: task.hasRemainingImpact ? '安排剩余影响' : '重新分派',
            },
          ]
        : []),
      ...(task.canChangeStatus
        ? [
            {
              kind: 'task-status' as const,
              label:
                task.status === 'IN_PROGRESS' || task.status === 'SUBMITTED'
                  ? detail.knowledgeWorkflow
                    ? '取消关联任务'
                    : '退出任务'
                  : '恢复办理',
            },
          ]
        : []),
    ];
    const primary = paused
      ? undefined
      : (actions.find((action) => action.kind === 'verify') ?? actions[0]);
    const secondary = paused ? [] : actions.filter((action) => action !== primary);
    return {
      id: 'repair:' + task.id,
      title: `${directions[task.direction]} · 任务 #${task.id}`,
      owner: task.assigneeName,
      state: task.status,
      status:
        paused && ['IN_PROGRESS', 'SUBMITTED'].includes(task.status)
          ? '暂停'
          : task.hasRemainingImpact
            ? '影响待接续'
            : task.waitingExternal
              ? task.direction === 'SOURCE_DATA'
                ? '等待源系统修正或同步'
                : '等待修复生效'
              : task.status === 'SUBMITTED' && resolution.verification?.valid
                ? '复验通过'
                : taskStatusLabels[task.status],
      note: task.remainingImpact ?? task.scope,
      primary: primary && (
        <Button type="primary" onClick={() => onAction({ kind: primary.kind, taskId: task.id })}>
          {primary.label}
        </Button>
      ),
      body: (
        <>
          {/* 已做工作与下一步并排展示，只使用各自可见的正文。 */}
          {(progress?.workDone || progress?.nextStep) && (
            <dl className="feedback-task-progress">
              {progress.workDone && (
                <div>
                  <dt>已做工作</dt>
                  <dd className="feedback-text">{progress.workDone}</dd>
                </div>
              )}
              {progress.nextStep && (
                <div>
                  <dt>下一步安排</dt>
                  <dd className="feedback-text">{progress.nextStep}</dd>
                </div>
              )}
            </dl>
          )}
          {secondary.length > 0 && (
            <Space wrap>
              {secondary.map(({ kind, label }) => (
                <Button key={kind} type="link" onClick={() => onAction({ kind, taskId: task.id })}>
                  {label}
                </Button>
              ))}
            </Space>
          )}
          {resolution.canSubmitKnowledge && (
            <div className="feedback-work-links">
              <Link to={`/knowledge?source=${detail.issue.sourceId}`}>知识文档</Link>
              <Link to={`/test-cases?source=${detail.issue.sourceId}`}>标准题单</Link>
              <Link to={`/releases?source=${detail.issue.sourceId}`}>发布与版本</Link>
            </div>
          )}
          {/* 已提交的内容按任务独立回看，表单入口继续保留在任务上。 */}
          {(resolution.result || resolution.verification) && (
            <details className="feedback-sql">
              <summary>查看处理记录</summary>
              <ResolutionDetails detail={detail} task={task} />
            </details>
          )}
        </>
      ),
    };
  });
}

/** 诊断来自固定服务端分类，详情不输出调用或数据库原始异常。 */
const diagnostics: Record<string, string> = {
  QUERY_PROTOCOL_INVALID: '问数回包未通过格式核验',
  QUERY_PLAN_INVALID: '查询计划超出本轮依据',
  QUERY_BINDING_CONFLICT: '补充后仍无法绑定已发布口径',
  QUERY_SEMANTIC_MISMATCH: '查询计划与用户意图不一致',
  // 知识缺口按实际缺失能力展示，不能将未授权的诊断内容直接回显。
  MISSING_SHARE_EXCLUSION: '缺少排除条件的分子口径',
  MISSING_SHARE_UNION: '缺少多取值合并的分子口径',
  MISSING_SHARE_BASE: '占比的分母范围与发布口径不一致',
  MISSING_ROW_GRAIN: '缺少明细行计数口径',
  MISSING_WEIGHT_BASIS: '权重与已确认的均值公式不一致',
  MISSING_UNIT_SCALE: '缺少输出单位换算规则',
  MISSING_SUM_GRAIN: '缺少按组内唯一键去重后求和的口径',
  QUERY_DOCUMENT_GAP: '已召回的发布内容不足',
  QUERY_RETRIEVAL_MISS: '没有检索到可用依据',
  NO_PUBLISHED_KNOWLEDGE: '数据源暂无生效知识',
  INSUFFICIENT_KNOWLEDGE: '当前知识不足以确认查询口径',
  MODEL_CONFIGURATION_UNAVAILABLE: '问数模型配置不可用',
  MODEL_AUTH: '模型服务鉴权失败',
  MODEL_QUOTA: '模型服务额度不足，请联系管理员核对。',
  MODEL_RATE_LIMIT: '模型服务限流',
  MODEL_FORMAT: '模型返回格式不符合要求',
  MODEL_RESULT_UNKNOWN: '模型调用结果待核查',
  MODEL_RECORD_UNAVAILABLE: '模型调用记录暂不可用',
  QUERY_STEP_TIMEOUT: '模型步骤超时',
  QUERY_RUNTIME_FAILURE: '问数处理异常',
  QUERY_LEASE_EXPIRED: '处理租约已到期',
  SOURCE_EXECUTION_UNCERTAIN: '源端执行状态待核实',
};
const phaseLabels: Record<string, string> = {
  RETRIEVING: '理解问题或检索知识',
  GENERATING: '确定查询条件',
  CHECKING: '核对口径和权限',
  EXECUTING: '执行查询',
  FINALIZING: '核对查询结果',
};
const executionLabels: Record<string, string> = {
  NOT_SUBMITTED: '未执行',
  RUNNING: '执行中',
  SUCCEEDED: '已执行',
  UNKNOWN: '待核实',
};

/**
 * 自动来源提供实际失败节点、证据身份和执行状态，便于直接分派。
 */
function QueryIncidents({
  incidents = [],
}: {
  /** 允许回看的未交付问数诊断。 */
  incidents?: QueryIncident[];
}) {
  if (incidents.length === 0) {
    // 无可显示的诊断时直接收起该段，问答和引用仍可单独回看。
    return null;
  }
  return (
    <section className="feedback-evidence-section" aria-label="问数诊断">
      <h3>问数诊断</h3>
      <ul className="feedback-entries">
        {incidents.map((incident) => (
          <li key={incident.requestId}>
            <strong>{diagnostics[incident.diagnostic] ?? '问数未完成'}</strong>
            <Descriptions
              size="small"
              column={{ xs: 1, sm: 1, md: 2 }}
              items={[
                {
                  key: 'request',
                  label: '原问数编号',
                  span: 'filled',
                  children: <span className="feedback-evidence-id">{incident.requestId}</span>,
                },
                { key: 'time', label: '发生时间', children: displayTime(incident.failedAt) },
                { key: 'phase', label: '所在阶段', children: phaseLabels[incident.phase] ?? '—' },
                {
                  key: 'execution',
                  label: '源端执行',
                  children: executionLabels[incident.executionState] ?? '—',
                },
              ]}
            />
          </li>
        ))}
      </ul>
    </section>
  );
}

/**
 * 同一原回答在归因工作区和证据页复用，展示服务端已经核权的原说明及限量数据。
 */
function originalAnswer(detail: IssueDetail) {
  const question = detail.question;
  if (detail.evidenceRestricted || !question) {
    // 原问不可见时也隐藏由该记录引用的回答正文。
    return undefined;
  }
  const data = question.answerData;
  if (!question.answerText && !data) {
    // 自动线索只回看当时的诊断，点踩记录在原回答不可回看时提示实际状态。
    return detail.incidents?.length
      ? (diagnostics[detail.incidents[0].diagnostic] ?? '当次问数未完成')
      : '原回答当前不可回看';
  }
  return (
    <>
      {/* 先读原说明，再以同一查询结果中的样本行核对用户所见。 */}
      {question.answerText && <p className="feedback-text">{question.answerText}</p>}
      {data && (
        <>
          <Table
            aria-label="当时的数据结果"
            size="small"
            pagination={false}
            scroll={{ x: 'max-content' }}
            rowKey="index"
            dataSource={data.rows.map((values, index) => ({ index, values }))}
            columns={data.columns.map((column, index) => ({
              key: column.name,
              title: column.label,
              render: (_, row) => row.values[index] ?? '—',
            }))}
          />
          {data.truncated && <small className="muted">显示原结果的部分数据</small>}
        </>
      )}
    </>
  );
}

/**
 * 原问证据区保留历史真实引用，受限、缺失和已知内容分别显示。
 */
function IssueEvidence({
  detail,
}: {
  /** 当前仍获准展示的原问和反馈证据。 */
  detail: IssueDetail;
}) {
  const question = detail.question;
  const automatic = detail.issue.origin.startsWith('QUERY_');
  if (detail.evidenceRestricted || !question) {
    return (
      <>
        <Alert showIcon type="info" title="当前无权查看原问题与业务证据" className="form-alert" />
        {automatic && <QueryIncidents incidents={detail.incidents} />}
      </>
    );
  }
  return (
    <div className="feedback-evidence-grid">
      <div className="feedback-evidence-main">
        {/* 问答和当时的补充按阅读顺序展开，长答案和结果表仍留在正文一侧。 */}
        <section className="feedback-evidence-section" aria-label="原问题">
          <h3>问答原文</h3>
          <dl className="feedback-question-thread">
            <div>
              <dt>原问题</dt>
              <dd className="feedback-text feedback-evidence-question">
                {question.question ?? '原问题受限'}
              </dd>
            </div>
            {question.supplement && (
              <div>
                <dt>用户补充</dt>
                <dd className="feedback-text">{question.supplement}</dd>
              </div>
            )}
            <div>
              <dt>当时的回答</dt>
              <dd>{originalAnswer(detail)}</dd>
            </div>
          </dl>
        </section>
        {automatic ? (
          <QueryIncidents incidents={detail.incidents} />
        ) : (
          <section className="feedback-evidence-section" aria-label="点踩原因">
            <h3>点踩原因</h3>
            {detail.reports.length ? (
              <ul className="feedback-entries">
                {detail.reports.map((report) => (
                  <li key={report.id}>
                    <p className="feedback-text">{report.reason ?? '原文受限或已到期'}</p>
                    <time dateTime={report.occurredAt}>{displayTime(report.occurredAt)}</time>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="feedback-meta">暂无点踩记录</p>
            )}
          </section>
        )}
      </div>
      {/* 引用、口径、时间与编号分别承接整栏宽度，缺少引用时仍保留已有执行信息。 */}
      <aside className="feedback-evidence-reference" aria-label="当次查询依据">
        <header className="feedback-evidence-heading">
          <h3>原回答引用</h3>
          {question.incomplete && <Status value="incomplete" label="证据不完整" />}
        </header>
        <dl className="feedback-evidence-facts">
          {question.evidence && (
            <div>
              <dt>知识依据</dt>
              <dd className="feedback-text">
                {`${question.evidence.title} · r${question.evidence.revision} · 片段 ${question.evidence.fragment + 1}`}
              </dd>
            </div>
          )}
          {question.scope && (
            <div>
              <dt>查询口径</dt>
              <dd className="feedback-text">{question.scope}</dd>
            </div>
          )}
          <div>
            <dt>{automatic ? '原问数编号' : '原回答编号'}</dt>
            <dd className="feedback-evidence-id">{question.answerId}</dd>
          </div>
          {question.executedAt && (
            <div>
              <dt>查询时间</dt>
              <dd>
                <time dateTime={question.executedAt}>{displayTime(question.executedAt)}</time>
              </dd>
            </div>
          )}
        </dl>
        {question.sql && (
          <details className="feedback-sql">
            <summary>查看 SQL</summary>
            <pre>{question.sql}</pre>
          </details>
        )}
      </aside>
    </div>
  );
}

/**
 * 正式队列详情展示当前责任、办理入口和按权限返回的同一历史证据。
 */
export function FeedbackIssuePage() {
  const { id } = useParams();
  const navigate = useNavigate();
  const location = useLocation();
  const cache = useQueryClient();
  const session = useContext(SessionContext);
  const parent = workspaceParent('/feedback/:id', location, session?.permissionCodes ?? []);
  const backLabel = parent?.label === '反馈概览' ? '返回概览' : '返回队列';
  const [action, setAction] = useState<WorkAction>();
  const workspaceRoot = useRef<HTMLElement>(null);
  // 地址是页签的唯一来源，未知或重复值回到默认办理页。
  const queueParams = new URLSearchParams(location.search);
  const tabs = queueParams.getAll('tab');
  const tab =
    tabs.length === 1 && (tabs[0] === 'evidence' || tabs[0] === 'history') ? tabs[0] : 'work';
  // 打开关联事项只沿用队列条件，不继承当前事项的页签。
  queueParams.delete('tab');
  const queueSearch = queueParams.size ? '?' + queueParams.toString() : '';
  const [taskSelection, setTaskSelection] = useState<{
    /** 限定选择状态所属的事项。 */
    issueId: string;
    /** 当前选中的关联任务编号。 */
    taskId?: string;
  }>();
  const entry = location.state as {
    /** 是否从个人待办入口进入。 */
    feedbackFromTodo?: boolean;
    /** 待办要求优先展现的办理任务。 */
    feedbackTodoTask?: string;
    /** 同一次详情访问的初始历史记录，切换页签后仍用于关联办理结果。 */
    feedbackDetailKey?: string;
  } | null;
  const detailKey = entry?.feedbackDetailKey ?? location.key;
  const taskId =
    taskSelection?.issueId === id
      ? (taskSelection?.taskId ?? 'main')
      : entry?.feedbackFromTodo
        ? entry.feedbackTodoTask
        : undefined;
  const [primarySlot, setPrimarySlot] = useState<HTMLDivElement | null>(null);
  const [lifecycleAction, setLifecycleAction] = useState<{
    /** 本次登记、归并或重开动作。 */
    kind: LifecycleAction;
    /** 办理补充记录时对应的编号。 */
    supplementId?: string;
  }>();
  const focused = useRef<string | undefined>(undefined);
  const detail = useQuery({
    queryKey: ['feedback-issue', id],
    queryFn: pollingRead<IssueDetail>('/feedback/issues/' + id),
    enabled: Boolean(id),
    retry: false,
    refetchInterval: 4500,
    refetchOnWindowFocus: 'always',
  });
  const row = detail.isError ? undefined : detail.data;
  // 同一详情响应固定事项版本与已经确认的办理主线。
  const guided = row?.knowledgeWorkflow ?? undefined;

  useEffect(() => {
    // 同一事项刷新证据时不抢焦点，仅进入详情时定位标题。
    if (!row || focused.current === row.issue.id) return;
    focused.current = row.issue.id;
    document.getElementById('feedback-detail-title')?.focus({ preventScroll: true });
  }, [row]);

  /**
   * 页签与办理区快捷入口共用路由跳转，保留待办任务、概览来源和本次办理回执。
   */
  function setTab(next: string) {
    const search = new URLSearchParams(queueParams);
    if (next !== 'work') search.set('tab', next);
    navigate(
      { search: search.toString(), hash: location.hash },
      { state: { ...entry, feedbackDetailKey: detailKey } },
    );
  }

  /**
   * 返回列表延续筛选与页码，定位原事项。
   */
  function back() {
    navigate(parent?.url ?? '/feedback', { state: parent?.state });
  }

  /**
   * 保存或因权限变化重读时同步后台列表的实际状态。
   */
  async function refresh(reason?: 'saved') {
    await cache.invalidateQueries({ queryKey: ['feedback-issues'] });
    const current = await detail.refetch();
    const updated = current.isSuccess ? current.data : undefined;
    if (
      reason === 'saved' &&
      backLabel === '返回队列' &&
      row &&
      updated?.issue.id === row.issue.id
    ) {
      // 回执只用于这次详情返回，普通查阅、冲突重读和返回概览不写入。
      cache.setQueryData<FeedbackQueueChange>(feedbackQueueReturnKey(detailKey), (previous) => ({
        issueId: updated.issue.id,
        previousStatus: previous?.previousStatus ?? row.issue.status,
        status: updated.issue.status,
      }));
    }
    return updated;
  }

  if (!row) {
    return (
      <section className="panel">
        <ReadState loading={detail.isPending} error={detail.error} retry={detail.refetch}>
          {null}
        </ReadState>
        <Button onClick={back}>{backLabel}</Button>
      </section>
    );
  }
  const issue = row.issue;
  const selectedTask = row.tasks?.find((task) => task.id === action?.taskId);
  const actionKind = action?.kind;
  return (
    <article
      ref={workspaceRoot}
      className="panel feedback-detail"
      aria-labelledby="feedback-detail-title"
    >
      {/* 页首固定责任和状态，业务正文在各自页签内阅读。 */}
      <header className="feedback-detail-header">
        <div className="feedback-heading">
          <div className="feedback-identity">
            <h2 id="feedback-detail-title" tabIndex={-1}>
              {issue.summary
                ? (!row.evidenceRestricted && row.question?.question) || issue.summary
                : '事项 #' + issue.id}
            </h2>
          </div>
          <Status
            value={issue.status}
            label={workStatus(row, guided) ?? statusLabels[issue.status]}
          />
        </div>
        <dl className="feedback-issue-meta">
          <div>
            <dt>数据源</dt>
            <dd>{issue.sourceName}</dd>
          </div>
          <div>
            <dt>来源</dt>
            <dd>{originLabels[issue.origin] ?? issue.origin}</dd>
          </div>
          {issue.assigneeId && (
            <div>
              <dt>反馈负责人</dt>
              <dd>
                {issue.assigneeName ?? '待分派'}
                {row.canAssign && (
                  <Button type="link" onClick={() => setAction({ kind: 'assign' })}>
                    转派反馈
                  </Button>
                )}
              </dd>
            </div>
          )}
        </dl>
      </header>
      <Tabs
        className="feedback-detail-tabs"
        activeKey={tab}
        onChange={setTab}
        items={[
          {
            key: 'work',
            label: '办理',
            children: (
              <section aria-label="核查结论">
                <FeedbackKnowledgeWorkflow
                  detail={row}
                  workflow={guided}
                  refresh={refresh}
                  workspaceRoot={workspaceRoot}
                  onAction={(kind) => setAction({ kind })}
                  primarySlot={tab === 'work' ? primarySlot : undefined}
                  repairTasks={repairEntries(row, setAction)}
                  taskId={taskId}
                  openMyTask={entry?.feedbackFromTodo === true}
                  onSelectTask={(selected) =>
                    setTaskSelection({ issueId: issue.id, taskId: selected })
                  }
                  addRepair={
                    row.canAssign &&
                    row.direction !== 'UNDETERMINED' &&
                    issue.status !== 'PENDING_SUPPLEMENT'
                      ? () => setAction({ kind: 'add-task' })
                      : undefined
                  }
                  originalResponse={originalAnswer(row)}
                  viewRecords={() => setTab('history')}
                  viewEvidence={() => setTab('evidence')}
                  requestSupplement={
                    row.lifecycle?.supplementTargets.length
                      ? () => setLifecycleAction({ kind: 'supplement' })
                      : undefined
                  }
                >
                  <ResolutionDetails detail={row} />
                  <LifecyclePanel
                    detail={row}
                    search={queueSearch}
                    onAction={(kind, supplementId) => setLifecycleAction({ kind, supplementId })}
                  />
                </FeedbackKnowledgeWorkflow>
              </section>
            ),
          },
          { key: 'evidence', label: '原问题与证据', children: <IssueEvidence detail={row} /> },
          {
            key: 'history',
            label: '记录与回告',
            // 浏览器后退时同步收起本页的记录弹窗，办理页的未提交内容仍保留。
            destroyOnHidden: true,
            children: <IssueHistory key={issue.id} detail={row} search={queueSearch} />,
          },
        ]}
      />
      {/* 各页签共用底栏办理入口，动作按详情返回的资格显示。 */}
      <footer className="feedback-detail-footer">
        <Button onClick={back}>{backLabel}</Button>
        <div className="feedback-detail-actions">
          {/* 合并作为整条事项的次要动作，随底栏保留。 */}
          {row.lifecycle?.canMerge && (
            <Button onClick={() => setLifecycleAction({ kind: 'merge' })}>合并重复事项</Button>
          )}
          {/* 分派完成后，由当前环节统一提供底栏办理动作。 */}
          {row.canAssign && workState(row, guided) === 'ASSIGN' && (
            <Button type="primary" onClick={() => setAction({ kind: 'assign' })}>
              分派负责人
            </Button>
          )}
          {tab === 'history' && workState(row, guided) === 'DONE' && row.lifecycle?.canReopen && (
            <Button type="primary" onClick={() => setLifecycleAction({ kind: 'reopen' })}>
              凭新证据重开
            </Button>
          )}
          <div className="feedback-footer-primary" ref={setPrimarySlot} />
        </div>
      </footer>
      {/* 事项关系与补充弹窗独立承接原页面上下文。 */}
      {lifecycleAction && (
        <FeedbackLifecycleDialog
          kind={lifecycleAction.kind}
          supplementId={lifecycleAction.supplementId}
          detail={row}
          refresh={refresh}
          close={() => setLifecycleAction(undefined)}
        />
      )}
      {/* 模态表单保留主事项版本，任务动作额外提交确切的任务编号。 */}
      {actionKind &&
        (actionKind === 'assign' ||
        actionKind === 'review' ||
        actionKind === 'add-task' ||
        actionKind === 'assign-task' ||
        actionKind === 'task-status' ? (
          <FeedbackActionDialog
            kind={actionKind}
            detail={row}
            task={selectedTask}
            refresh={refresh}
            close={() => setAction(undefined)}
          />
        ) : (
          // 证据失权后清掉弹窗内此前载入的受限正文。
          <FeedbackResolutionDialog
            key={String(row.evidenceRestricted)}
            kind={actionKind}
            detail={row}
            task={selectedTask}
            knowledgeRoute={
              guided?.route === 'GOVERNANCE' || guided?.route === 'KNOWLEDGE'
                ? guided.route
                : undefined
            }
            refresh={refresh}
            close={() => setAction(undefined)}
          />
        ))}
    </article>
  );
}
