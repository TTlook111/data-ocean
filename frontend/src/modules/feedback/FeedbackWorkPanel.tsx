import { CheckOutlined } from '@ant-design/icons';
import { Button, Dropdown } from 'antd';
import type { ReactNode } from 'react';
import { Status } from '../../shared/Records';
import type { KnowledgeWorkflow } from './types';
import { directions, statusLabels, type IssueDetail } from './types';

/** 事项主任务使用与核查、修订、发布相同的阶段名称。 */
export const feedbackStepTitles = {
  ASSIGN: '分派负责人',
  LOCATE: '确认归因',
  WAITING: '等待用户补充',
  GOVERNANCE: '修正治理',
  DOCUMENT: '更新受影响文档',
  RELEASE: '发布生效',
  VERIFY: '原问复验',
  CLOSE: '结案回告',
  EXISTING: '关联生效版本',
  HANDOFF: '跟进修复与生效',
  EXTERNAL_WAIT: '等待外部修复生效',
  EXTERNAL_VERIFY: '复验实际修复',
  EXPLAIN: '说明结案',
  DONE: '已办结',
} as const;

/** 当前任务标题、状态与提示采用原型的办理语义。 */
const descriptions: Record<keyof typeof feedbackStepTitles, [string, string, string]> = {
  ASSIGN: ['为这条反馈分派负责人', '待分派', '先确定由谁核查原问题。'],
  LOCATE: ['核查原问题与依据', '待定位', ''],
  WAITING: ['等待原提问人补充', '待补充', '收到所需资料后继续确认归因。'],
  GOVERNANCE: ['修正确认的治理条目', '待修正', '确认新治理依据后，按实际引用核对受影响文档。'],
  DOCUMENT: [
    '按新治理依据更新受影响文档',
    '待更新文档',
    '逐篇核对正文和治理依据，全部确认后进入发布。',
  ],
  RELEASE: ['核对改动并发布生效', '待发布', '核对本次必要的正文和依据修订。'],
  VERIFY: ['用生效版本重跑原问题', '待复验', '核对当前结果是否覆盖原问题。'],
  CLOSE: ['复验已通过，可以结案', '待结案', '核对回告内容后，向原提问人反馈结果。'],
  EXISTING: ['核对可复用的生效修复', '待关联版本', '关联已经生效并且覆盖原问题的版本。'],
  HANDOFF: ['记录修复移交', '待移交', '填写接手团队和交接依据。'],
  EXTERNAL_WAIT: ['等待外部修复生效', '等待生效', '实际修复生效后登记结果。'],
  EXTERNAL_VERIFY: ['核对实际修复结果', '待复验', '按原问题和修复证据核实效果。'],
  EXPLAIN: ['核实结论后说明结案', '待结案', '确认可向提问人说明的结论。'],
  DONE: ['已办结', '已办结', ''],
};

/** 一张任务表承载主流程、补充核查和独立修复的办理入口。 */
export type FeedbackTaskEntry = {
  /** 用于在主线与任务间切换的稳定标识。 */
  id: string;
  /** 当前要完成的办理事项。 */
  title: string;
  /** 实际责任人或责任团队。 */
  owner: string;
  /** 对应的业务状态代码。 */
  state: string;
  /** 面向办理人展示的阶段名称。 */
  status: string;
  /** 本次任务需要关注的说明。 */
  note?: string | null;
  /** 当前环节仍在等待的前置工作。 */
  dependency?: string;
  /** 展开后的证据或处理内容。 */
  body?: ReactNode;
  /** 当前账号可以执行的主要操作。 */
  primary?: ReactNode;
};

/**
 * 将事项头部和当前任务使用的阶段状态统一到反馈侧。
 */
export function workState(detail: IssueDetail, workflow?: KnowledgeWorkflow | null) {
  if (detail.issue.status === 'PENDING_SUPPLEMENT') return 'WAITING';
  if (workflow) return workflow.currentStep;
  if (['RESOLVED', 'CLOSED_OTHER', 'MERGED'].includes(detail.issue.status)) return 'DONE';
  return detail.issue.assigneeId ? 'LOCATE' : 'ASSIGN';
}

/**
 * 由真实事项阶段计算详情标签，队列仍展示聚合状态。
 */
export function workStatus(detail: IssueDetail, workflow?: KnowledgeWorkflow | null) {
  const stage = workState(detail, workflow);
  if (stage === 'HANDOFF' && workflow?.handoffPending) {
    // 和队列下一步一致，已经记录的移交显示为等待接手。
    return '等待接手确认';
  }
  return stage === 'DONE' ||
    detail.issue.status === 'PENDING_SUPPLEMENT' ||
    !statusLabels[detail.issue.status]
    ? undefined
    : descriptions[stage][1];
}

/**
 * 工作区使用原型的主任务、处理任务表格和右侧状态阅读顺序。
 */
export function FeedbackWorkPanel({
  detail,
  workflow,
  error,
  updateReview,
  requestSupplement,
  openAssignment,
  addCheck,
  addRepair,
  selectedTask,
  blockedTask,
  onSelectTask,
  tasks,
  children,
}: {
  /** 当前办理事项及其归因证据。 */
  detail: IssueDetail;
  /** 经服务端确认的知识办理路线。 */
  workflow?: KnowledgeWorkflow | null;
  /** 本次办理故障对应的页面提示。 */
  error?: ReactNode;
  /** 调整已登记的核实结论。 */
  updateReview?: () => void;
  /** 从当前事项的核查上下文请求原提问人补充。 */
  requestSupplement?: () => void;
  /** 进入当前责任分配。 */
  openAssignment?: () => void;
  /** 补充独立的核查事项。 */
  addCheck?: () => void;
  /** 新增关联修复任务。 */
  addRepair?: () => void;
  /** 当前工作区选中的任务。 */
  selectedTask?: FeedbackTaskEntry;
  /** 阻止主线前进的前置任务。 */
  blockedTask?: FeedbackTaskEntry;
  /** 切换到指定任务继续处理。 */
  onSelectTask: (id?: string) => void;
  /** 主线和关联任务的展示顺序。 */
  tasks: FeedbackTaskEntry[];
  /** 当前阶段允许展示的业务内容。 */
  children?: ReactNode;
}) {
  const stage = workState(detail, workflow);
  const handoffPending = stage === 'HANDOFF' && workflow?.handoffPending;
  const [heading, taskStatus, description] = handoffPending
    ? ['等待接手确认', '等待接手确认', '接手团队确认后，继续跟踪修复生效。']
    : descriptions[stage];
  const directChapter = stage === 'DOCUMENT' && workflow?.route === 'KNOWLEDGE';
  const currentTitle = blockedTask
    ? blockedTask.id.startsWith('check:')
      ? '等待核查结果'
      : '等待关联修复'
    : directChapter
      ? '更新已确认的文档章节'
      : heading;
  const review = detail.latestReview?.rootCause ?? detail.latestReview?.note;
  const workNote = blockedTask
    ? (blockedTask.dependency ?? '关联修复通过复验后继续。')
    : directChapter
      ? '核对当前正文及依据，确认修订后进入发布。'
      : description;
  const currentHandler = workflow?.steps.find((step) => step.code === stage)?.handlerName;
  const handler = currentHandler ?? detail.issue.assigneeName;
  const evidence = detail.evidenceRestricted ? undefined : detail.question?.evidence;
  const steps: {
    /** 知识流程的实际环节代码。 */
    code: keyof typeof feedbackStepTitles;
    /** 当前负责该环节的办理人。 */
    handlerName: string | null;
  }[] = workflow
    ? [{ code: 'LOCATE', handlerName: null }, ...workflow.steps]
    : [{ code: stage, handlerName: null }];
  const active =
    stage === 'DONE'
      ? steps.length
      : stage === 'WAITING' && workflow
        ? 0
        : steps.findIndex((step) => step.code === stage);
  const pending = workflow?.chapters?.filter((chapter) => !chapter.confirmedRevisionId).length;
  const showPending = stage === 'DOCUMENT' && pending != null;

  return (
    <div className="feedback-work-grid">
      <div className="feedback-work-main">
        <section
          className="feedback-current-work"
          aria-label={selectedTask?.title ?? '当前反馈办理流程'}
          aria-live="polite"
        >
          {/* 办理标题和操作共用一行，引用紧随标题，核查原文从记录与回告查看。 */}
          {selectedTask && (
            <small className="feedback-selected-task-label">{selectedTask.title}</small>
          )}
          <header className="feedback-stage-heading">
            <h3>{selectedTask?.status ?? currentTitle}</h3>
            {((review && updateReview) || (!selectedTask && requestSupplement)) && (
              <div className="feedback-task-tools">
                {review && updateReview && (
                  <Button type="link" onClick={updateReview}>
                    更新核查结论
                  </Button>
                )}
                {!selectedTask && requestSupplement && (
                  <Button type="link" onClick={requestSupplement}>
                    请求用户补充
                  </Button>
                )}
              </div>
            )}
          </header>
          {selectedTask ? (
            <>
              {selectedTask.note && <p className="feedback-text">{selectedTask.note}</p>}
              {selectedTask.body}
            </>
          ) : (
            <>
              {workNote && <p>{workNote}</p>}
              {(evidence || showPending || (handoffPending && workflow?.handoff)) && (
                <dl className="feedback-current-reference">
                  {handoffPending && workflow?.handoff ? (
                    <>
                      {/* 回看已经登记的接手对象，交接记录可从办理入口继续更新。 */}
                      <dt>接手团队</dt>
                      <dd>{workflow.handoff.team}</dd>
                    </>
                  ) : showPending ? (
                    <>
                      <dt>待处理</dt>
                      <dd>
                        {pending} / {workflow?.chapters?.length} 项
                      </dd>
                    </>
                  ) : (
                    evidence && (
                      <>
                        <dt>原回答引用</dt>
                        <dd>
                          {evidence.title} · r{evidence.revision}
                        </dd>
                      </>
                    )
                  )}
                </dl>
              )}
              {error}
            </>
          )}
        </section>
        {(handler || tasks.length > 0) && (
          <section className="feedback-task-board" aria-label="处理任务">
            <header className="feedback-stage-heading">
              <h3>处理任务</h3>
              <div className="feedback-task-tools">
                {openAssignment && <Button onClick={openAssignment}>分派环节</Button>}
                {(addCheck || addRepair) && (
                  <Dropdown
                    trigger={['click']}
                    menu={{
                      items: [
                        ...(addCheck ? [{ key: 'check', label: '补充核查' }] : []),
                        ...(addRepair ? [{ key: 'repair', label: '独立修复' }] : []),
                      ],
                      onClick: ({ key }) => {
                        // 子任务的两种类型使用各自的适用表单。
                        (key === 'check' ? addCheck : addRepair)?.();
                      },
                    }}
                  >
                    <Button>新增关联任务</Button>
                  </Dropdown>
                )}
              </div>
            </header>
            <table className="feedback-current-task-table" aria-label="处理任务">
              <thead>
                <tr>
                  <th>任务</th>
                  <th>办理人</th>
                  <th>状态</th>
                  <th>处理说明</th>
                </tr>
              </thead>
              <tbody>
                {handler && (
                  <tr className={!selectedTask ? 'is-selected' : undefined}>
                    <th scope="row">
                      <Button
                        type="link"
                        aria-pressed={!selectedTask}
                        onClick={() => onSelectTask()}
                      >
                        {directions[detail.direction as keyof typeof directions] ?? '反馈办理'}
                      </Button>
                    </th>
                    <td>{handler}</td>
                    <td>
                      <Status
                        value={detail.issue.status}
                        label={
                          blockedTask ? '等待关联任务' : stage === 'LOCATE' ? '待核查' : taskStatus
                        }
                      />
                    </td>
                    <td>{currentTitle}</td>
                  </tr>
                )}
                {tasks.map((task) => (
                  <tr
                    key={task.id}
                    className={selectedTask?.id === task.id ? 'is-selected' : undefined}
                  >
                    <th scope="row">
                      <Button
                        type="link"
                        aria-pressed={selectedTask?.id === task.id}
                        onClick={() => onSelectTask(task.id)}
                      >
                        {task.title}
                      </Button>
                    </th>
                    <td>{task.owner}</td>
                    <td>
                      <Status value={task.state} label={task.status} />
                    </td>
                    <td>
                      {task.note}
                      {task.dependency && <small>{task.dependency}</small>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </section>
        )}
        {!selectedTask && children}
      </div>
      <aside className="feedback-progress-rail" aria-label="办理进度">
        <h3>办理进度</h3>
        <ol>
          {steps.map((item, index) => (
            <li
              key={item.code}
              aria-current={index === active ? 'step' : undefined}
              className={index < active ? 'feedback-progress-done' : undefined}
            >
              <span className="feedback-progress-mark" aria-hidden="true">
                {index < active && <CheckOutlined />}
              </span>
              <span>
                {stage === 'WAITING' && index === active
                  ? feedbackStepTitles.WAITING
                  : item.code === 'DOCUMENT' && directChapter
                    ? '修订知识章节'
                    : feedbackStepTitles[item.code]}
              </span>
              {item.handlerName && <small>{item.handlerName}</small>}
            </li>
          ))}
        </ol>
      </aside>
    </div>
  );
}
