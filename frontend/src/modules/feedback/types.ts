import type { KnowledgeFact } from '../knowledge/types';
import type { QueryResult } from '../query/types';

/** 固定到本轮事项的受影响章节。 */
export type FeedbackChapter = {
  /** 受影响的知识文档编号。 */
  documentId: string;
  /** 原文档内从零开始的章节位置。 */
  chapterIndex: number;
  /** 文档标题。 */
  title: string;
  /** 本轮需要核对的章节标题。 */
  sectionTitle: string;
  /** 本轮返工对照的原始修订编号。 */
  baselineRevisionId: string;
  /** 返工后已确认的修订编号，未确认时为空。 */
  confirmedRevisionId: string | null;
  /** 已生效的发布绑定编号，未发布时为空。 */
  bindingId: string | null;
};

/**
 * 环节和办理权限均取服务端回读，不在界面推断资格。
 */
export type KnowledgeWorkflow = {
  /** 本轮已确认的处理路线。 */
  route:
    | 'GOVERNANCE'
    | 'KNOWLEDGE'
    | 'EXISTING'
    | 'SOURCE_DATA'
    | 'TECHNICAL'
    | 'EXPECTED'
    | 'UNLOCATED';
  /** 本轮处理范围的并发校验版本。 */
  scopeVersion: number;
  /** 当前停留的办理环节。 */
  currentStep: StepCode | 'DONE' | 'LOCATE';
  /** 能否办理当前环节。 */
  canWork: boolean;
  /** 能否安排环节办理人。 */
  canAssign: boolean;
  /** 能否提交核查结论。 */
  canReview: boolean;
  /** 当前章节办理人可以调整待发布的确认。 */
  canReopenChapter?: boolean;
  /** 授权可见的治理对象与章节定位。 */
  fact?: KnowledgeFact['target'] | null;
  /** 当前绑定的治理事实修订编号。 */
  factRevisionId?: string | null;
  /** 原治理依据是否已经修订。 */
  governanceRevised?: boolean;
  /** 当前处理的文档编号。 */
  documentId?: string | null;
  /** 当前办理章节在文档中的位置。 */
  chapterIndex?: number | null;
  /** 依实际顺序展示提前分派或默认办理人。 */
  steps: {
    /** 办理环节代码。 */
    code: StepCode;
    /** 环节办理人编号。 */
    handlerId: string;
    /** 当前办理人姓名。 */
    handlerName: string;
    /** 该环节是否已委托办理。 */
    delegated: boolean;
  }[];
  /** 当期补充核查，包括该账号可提交的结论入口。 */
  checks: {
    /** 补充核查任务编号。 */
    id: number;
    /** 接收核查任务的人员姓名。 */
    handlerName: string;
    /** 必须完成核查后才能通过的环节。 */
    requiredStep: StepCode | null;
    /** 需要补充核实的范围。 */
    scope?: string;
    /** 该核查任务的当前状态。 */
    state: string;
    /** 办理人提交的核查结论。 */
    result?: string;
    /** 当前用户能否提交核查结果。 */
    canSubmit: boolean;
    /** 能否撤销仍在等待的核查。 */
    canCancel?: boolean;
    /** 处理后是否仍有影响需要跟进。 */
    hasRemainingImpact?: boolean;
  }[];
  /** 治理路线的逐章工作清单。 */
  chapters?: FeedbackChapter[];
  /** 接手方和对应的交接记录。 */
  handoff?: {
    /** 被移交的团队或责任方。 */
    team: string;
    /** 可定位到交接记录的凭据。 */
    reference: string;
    /** 接手方是否已确认承接。 */
    accepted: boolean;
  } | null;
  /** 移交已登记，仍在等待接手确认。 */
  handoffPending?: boolean;
};

/** 与后端知识主线共用的显示顺序。 */
export type StepCode =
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

/** 队列的基础事项与当前责任。 */
export type Issue = {
  /** 仅供有权核对合并的处理人查看。 */
  preview?: FeedbackMergePreview | null;
  /** 反馈事项编号，供队列与详情互相定位。 */
  id: string;
  /** 原问题所属的数据源编号。 */
  sourceId: string;
  /** 有权回看的数据源名称。 */
  sourceName: string;
  /** 点踩或自动线索的来源类别。 */
  origin: string;
  /** 当前办理状态。 */
  status: string;
  /** 当前主负责人编号，待分派时为空。 */
  assigneeId: string | null;
  /** 主负责人姓名。 */
  assigneeName: string | null;
  /** 首次形成事项的时间。 */
  createdAt?: string;
  /** 最近一次办理时间。 */
  updatedAt: string;
  /** 当前权限允许展示的问题摘要。 */
  summary?: string;
  /** 汇集到该事项的反馈或线索数量。 */
  referenceCount?: number;
  /** 当前账号可继续办理的动作。 */
  nextAction?: string;
  /** 个人待办应直接打开的关联任务，主线以 main 标识。 */
  todoTask?: string | null;
};

/** 业务自由文本可能受限，操作人与责任关系仍可核对。 */
export type Activity = {
  /** 本次办理对应的事项版本。 */
  version: number;
  /** 时间线上记录的办理动作。 */
  action:
    | 'ASSIGNED'
    | 'STEP_ASSIGNED'
    | 'STEP_COMPLETED'
    | 'STEP_REOPENED'
    | 'CHECK_ASSIGNED'
    | 'CHECK_SUBMITTED'
    | 'CHECK_CANCELLED'
    | 'REVIEWED'
    | 'RESULT_SUBMITTED'
    | 'VERIFIED'
    | 'RECHECK_FAILED'
    | 'CLOSED'
    | 'TASK_ADDED'
    | 'TASK_ASSIGNED'
    | 'TASK_REVIEWED'
    | 'TASK_NO_CHANGE'
    | 'TASK_CANCELLED'
    | 'TASK_RESTORED'
    | 'SOURCE_FOLLOW_UP'
    | 'SOURCE_WAITING'
    | 'TECHNICAL_FOLLOW_UP'
    | 'TECHNICAL_WAITING'
    | 'SUPPLEMENT_ASKED'
    | 'SUPPLEMENT_ADDED'
    | 'SUPPLEMENT_ENDED'
    | 'MERGED'
    | 'MEMBER_ADDED'
    | 'UNMERGED'
    | 'MEMBER_REMOVED'
    | 'REOPENED';
  /** 执行本次动作的人员。 */
  actor: string;
  /** 该次分派确定的负责人。 */
  assignee: string | null;
  /** 当时记录的归因方向。 */
  direction: string | null;
  /** 办理人可披露的补充说明。 */
  note: string | null;
  /** 本次核实的问题成因。 */
  rootCause: string | null;
  /** 该次办理得出的结论。 */
  conclusion?: string | null;
  /** 业务动作实际发生的时间。 */
  occurredAt: string;
  /** 任务操作的事项内编号，主事项操作为空。 */
  taskId?: number | null;
  /** 合并或纠正所涉及的另一个事项。 */
  relatedIssueId?: string | null;
  /** 此事件所属处理轮次。 */
  completionRound?: number;
  /** 本轮结案后的结构化结果，旧记录可能没有可回查的编码。 */
  closureCode?: keyof typeof closeReasons | 'RESOLVED' | null;
};

/**
 * 技术与源数据跟进都记录已做工作和下一步。
 */
export const followUpActions = new Set<Activity['action']>([
  'SOURCE_FOLLOW_UP',
  'SOURCE_WAITING',
  'TECHNICAL_FOLLOW_UP',
  'TECHNICAL_WAITING',
]);

/** 详情由服务端决定可见证据和本次可执行操作。 */
export type IssueDetail = {
  /** 与队列一致的主事项信息。 */
  issue: Issue;
  /** 提交办理动作时用于核对并发变更的版本。 */
  version: number;
  /** 当前确认的处理方向。 */
  direction: string;
  /** 是否可重新安排责任人。 */
  canAssign: boolean;
  /** 是否可登记核查结果。 */
  canReview: boolean;
  /** 当前用户可见的原始证据是否受限。 */
  evidenceRestricted: boolean;
  /** 已交付原回答及获准回看的依据。 */
  question: {
    /** 反馈指向的原回答编号。 */
    answerId: string;
    /** 原提问内容，受限时为空。 */
    question: string | null;
    /** 该轮澄清时补充的条件。 */
    supplement: string | null;
    /** 原查询实际执行时间。 */
    executedAt: string | null;
    /** 原回答使用的知识修订与片段。 */
    evidence: {
      /** 所引用文档的标题。 */
      title: string;
      /** 引用时的文档修订序号。 */
      revision: number;
      /** 命中的知识片段序号。 */
      fragment: number;
      /** 用于定位确切修订的编号。 */
      revisionId?: string;
    } | null;
    /** 原结果实际统计口径。 */
    scope: string | null;
    /** 允许回看的原查询模板。 */
    sql: string | null;
    /** 反馈发生时已经交付且仍可回看的说明。 */
    answerText?: string | null;
    /** 原结果的限量预览，沿用问数的数据结构和可见范围。 */
    answerData?: QueryResult | null;
    /** 原回答证据是否不完整。 */
    incomplete: boolean;
  } | null;
  /** 本事项关联的反馈记录。 */
  reports: {
    /** 单条反馈编号。 */
    id: string;
    /** 允许披露的反馈原因。 */
    reason: string | null;
    /** 用户提交反馈的时间。 */
    occurredAt: string;
  }[];
  /** 未交付的原问仍有独立诊断证据。 */
  incidents?: QueryIncident[];
  /** 最近一次作出的核查判断。 */
  latestReview: Activity | null;
  /** 按办理过程保留的活动记录。 */
  activities: Activity[];
  /** 已登记的结果、复验与回告状态。 */
  resolution?: Resolution;
  /** 当前独立任务，未拆分的事项沿用原处理区。 */
  tasks?: FeedbackTask[];
  /** 原问题补充和主从记录仍保留各自归属。 */
  lifecycle?: FeedbackLifecycle;
  /** 与当前详情版本一起返回的知识主线。 */
  knowledgeWorkflow?: KnowledgeWorkflow | null;
};

/**
 * 原问关联的补充请求或已有说明。
 */
export type FeedbackSupplementEntry = {
  /** 补充记录编号。 */
  id: string;
  /** 原事项编号，只在后台可见。 */
  issueId?: string | null;
  /** 要补齐的业务信息，受限或到期时为空。 */
  prompt: string | null;
  /** 实际回复，受限或到期时为空。 */
  answer: string | null;
  /** 补充请求或主动说明的创建时间。 */
  requestedAt: string;
  /** 已回复时间，待回复时为空。 */
  answeredAt: string | null;
  /** 结束等待的处置类型，实际回复的记录为空。 */
  disposition?: FeedbackSupplementDisposition | null;
  /** 处置依据，只在获授权的后台详情可见。 */
  dispositionReason?: string | null;
  /** 负责人结束等待的时间。 */
  disposedAt?: string | null;
};

/**
 * 负责人对仍待回复的补充请求作出的处理结果。
 */
export type FeedbackSupplementDisposition = 'WITHDRAWN' | 'UNAVAILABLE';

/**
 * 实际回复或人工处置均会结束这条请求的等待。
 */
export function isSupplementPending(entry: FeedbackSupplementEntry) {
  return !entry.answeredAt && !entry.disposedAt;
}

/**
 * 后台可见的关系、补充及轮次状态。
 */
export type FeedbackLifecycle = {
  /** 当前归并的主事项。 */
  mainIssueId: string | null;
  /** 当前直接成员的原事项编号。 */
  memberIssueIds: string[];
  /** 每个允许补充的原问和该问题的实际提问人。 */
  supplementTargets: {
    /** 补充所归属的原事项编号。 */
    issueId: string;
    /** 需要补充说明的原问轮次。 */
    requestId: string;
    /** 原提问人的显示姓名。 */
    name: string;
    /** 可披露的原问题内容。 */
    question: string | null;
  }[];
  /** 当前授权下的补充记录。 */
  supplements: FeedbackSupplementEntry[];
  /** 当前主负责人能否处置组内的待回复请求。 */
  canDisposeSupplement?: boolean;
  /** 当前账号可发起人工合并。 */
  canMerge: boolean;
  /** 当前账号可纠正现有合并。 */
  canUnmerge: boolean;
  /** 当前账号可凭依据重开。 */
  canReopen: boolean;
  /** 沿用主事项的完成轮次。 */
  completionRound: number;
  /** 已形成的各轮次投递和已读状态。 */
  noticeRounds: {
    /** 本次结案回告的轮次。 */
    round: number;
    /** 该轮需处理的接收人总数。 */
    total: number;
    /** 等待派发的回告数。 */
    pending: number;
    /** 已投递的回告数。 */
    delivered: number;
    /** 仅可接收受限摘要的回告数。 */
    restricted: number;
    /** 因账号等条件未投递的回告数。 */
    suppressed: number;
    /** 接收人已读的回告数。 */
    readCount: number;
  }[];
};

/**
 * 同一主事项下分派给独立负责人的治理或技术任务。
 */
export type FeedbackTask = {
  /** 在主事项中保持稳定的任务编号。 */
  id: number;
  /** 任务实际办理方向。 */
  direction: 'KNOWLEDGE' | 'TECHNICAL' | 'SOURCE_DATA';
  /** 当前任务负责人编号。 */
  assigneeId: string;
  /** 当前负责人公开姓名。 */
  assigneeName: string;
  /** 任务范围，按原问证据权限裁剪。 */
  scope: string | null;
  /** 该任务当前办理状态。 */
  status: 'IN_PROGRESS' | 'SUBMITTED' | 'NO_CHANGE' | 'CANCELLED';
  /** 当前用户是否可以记录任务核查。 */
  canReview: boolean;
  /** 当前用户是否可以转派本任务。 */
  canAssign: boolean;
  /** 当前用户是否可以退出或恢复本任务。 */
  canChangeStatus: boolean;
  /** 等待技术修复生效、源系统修正或同步期间继续保留跟进责任。 */
  waitingExternal?: boolean;
  /** 已取消任务的剩余影响必须接续后才能完成主事项。 */
  hasRemainingImpact?: boolean;
  /** 任务完成后仍需跟进的影响说明。 */
  remainingImpact?: string | null;
  /** 本轮仍有效的进展，正文按原问证据权限裁剪。 */
  progress: {
    /** 已完成的排查、沟通或核对工作。 */
    workDone: string | null;
    /** 继续跟进的安排。 */
    nextStep: string | null;
  } | null;
  /** 本任务当前结果、复验和操作权限。 */
  resolution: Resolution;
};

/** 问数失败的安全定位信息，后台无需原文权限也能分派。 */
export type QueryIncident = {
  /** 产生自动线索的问数轮次。 */
  requestId: string;
  /** 原请求的终态。 */
  state: string;
  /** 发生异常的问数阶段。 */
  phase: string;
  /** 允许后台查阅的故障摘要。 */
  diagnostic: string;
  /** 对应源端执行的核实状态。 */
  executionState: string;
  /** 本次问数失败的发生时间。 */
  failedAt: string;
};

/** 评价与问数自动来源按实际成因独立呈现。 */
export const originLabels: Record<string, string> = {
  USER_DISLIKE: '问数点踩',
  QUERY_KNOWLEDGE_GAP: '问数知识缺口',
  QUERY_TECHNICAL_FAILURE: '技术失败',
};

/** 从处理结果到回告，各状态由服务端独立核验。 */
export type Resolution = {
  /** 是否可登记本轮处理结果。 */
  canSubmitResult: boolean;
  /** 是否可提交独立复验结论。 */
  canVerify: boolean;
  /** 是否可依据复验结果结案。 */
  canResolve: boolean;
  /** 是否可走说明结案分支。 */
  canCloseOther: boolean;
  /** 是否可提交知识修订结果。 */
  canSubmitKnowledge?: boolean;
  /** 当前有权保存源数据跟进或实际修正结果。 */
  canSaveSourceData?: boolean;
  /** 能否按原问题发起复验查询。 */
  canReplayQuestion?: boolean;
  /** 原问依赖前文，须用复验人本人同源会话中已重建的前轮。 */
  canRebuildQuestion?: boolean;
  /** 最近一次实际复验的问数轮次编号。 */
  recheckRequestId?: string | null;
  /** 已提交的处理结果及其生效依据。 */
  result: {
    /** 本次处理结果的修订版本。 */
    version: number;
    /** 结果对原问题的影响分类。 */
    impact: string;
    /** 可披露的处理结果摘要。 */
    summary: string | null;
    /** 处理人采用的核对方法。 */
    checkMethod: string | null;
    /** 外部修复记录或其他证据引用。 */
    reference: string | null;
    /** 已核对的回归范围和结果。 */
    regression: string | null;
    /** 处理结果正式提交的时间。 */
    submittedAt: string;
    /** 实际用于修正原问题的知识发布绑定。 */
    knowledgeBindingId?: string | null;
    /** 实际修正源系统的人员或团队，受限时不返回。 */
    sourceRepairer?: string | null;
  } | null;
  /** 对应处理结果的独立复验记录。 */
  verification: {
    /** 该复验记录的版本。 */
    version: number;
    /** 独立核对后通过或退回的决定。 */
    decision: 'PASSED' | 'FAILED';
    /** 当前处理依据下该结论是否仍有效。 */
    valid: boolean;
    /** 本次复验覆盖的业务场景。 */
    testScope: string | null;
    /** 独立对照的期望结果。 */
    expected: string | null;
    /** 实际观察到的复验结果。 */
    actual: string | null;
    /** 支持预期值的独立数据依据。 */
    dataBasis: string | null;
    /** 复验结论登记时间。 */
    verifiedAt: string;
    /** 用于此次复验的问数轮次，仅对获准人员返回。 */
    recheckRequestId?: string | null;
    /** 是否关联实际问数，编号只给对应执行人。 */
    questionReplay?: boolean;
  } | null;
  /** 结案后向提问人回告的进展。 */
  notice: {
    /** 站内回告当前投递状态。 */
    state: string;
    /** 回告实际发出的时间。 */
    sentAt: string | null;
    /** 原提问人确认已读的时间。 */
    readAt: string | null;
  } | null;
};

/** 产品内通知与业务正文独立，授权失效时省略原问链接。 */
export type FeedbackNotice = {
  /** 标记已读使用的站内通知编号。 */
  id: string;
  /** 当前接收人可见的回告内容。 */
  message: string;
  /** 可回看的原始数据源编号。 */
  sourceId: string | null;
  /** 可直接定位的首个原问轮次。 */
  requestId: string | null;
  /** 同一接收人本轮可访问的全部原问。 */
  requestIds?: string[];
  /** 本条通知投递时间。 */
  sentAt: string;
  /** 接收人首次已读时间，未读时为空。 */
  readAt: string | null;
};

/** 初步方向沿用原型，待核实也是有效的分派选择。 */
export const directions = {
  UNDETERMINED: '待核实',
  KNOWLEDGE: '业务知识',
  TECHNICAL: '技术问题',
  SOURCE_DATA: '源数据',
  DEFINITION: '口径解释',
  ACCESS: '权限限制',
} as const;

/** 只映射事实状态，避免把负责人变更误作处理完成。 */
/** 其他结案的原因选项和历史展示使用同一含义。 */
export const closeReasons = {
  NOT_REPRODUCED: '未复现',
  DEFINITION_CONFIRMED: '按现有口径确认无误',
  CANCELLED: '取消',
  OTHER: '其他',
};

export const statusLabels: Record<string, string> = {
  PENDING_ASSIGNMENT: '待分派',
  PENDING_SUPPLEMENT: '待补充',
  IN_PROGRESS: '处理中',
  PENDING_VERIFICATION: '待验证',
  RESOLVED: '已解决',
  CLOSED_OTHER: '其他结案',
  MERGED: '已合并',
};

/**
 * 同源候选和合并核对共用的获准原问信息。
 */
export type FeedbackMergePreview = {
  /** 当前权限允许回看的原问题。 */
  question: string;
  /** 原提问人的可见姓名。 */
  asker: string | null;
  /** 问数请求的创建时间。 */
  askedAt: string;
};

/**
 * 相似候选独立携带反馈类型和状态，顺序由当前许可的向量模型确定。
 */
export type FeedbackSimilarityCandidate = FeedbackMergePreview &
  Pick<Issue, 'id' | 'summary' | 'status'>;
