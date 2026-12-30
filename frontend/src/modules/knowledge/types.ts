import type { Target } from '../governance/types';

/** 文档和验证证据使用统一的治理类型名称。 */
export const factKindNames: Record<string, string> = {
  TABLE: '表说明',
  COLUMN: '字段',
  RELATION: '关联',
  METRIC: '指标',
};

/** 发布工作台查看修订时保留原查询和触发入口。 */
export type ReleaseRevisionReturn = {
  /** 原来发布页的来源、文档和分页查询。 */
  search: string;
  /** 返回后需要恢复焦点的触发按钮。 */
  focus: string;
  /** 从任务详情打开时返回该任务。 */
  taskId?: string;
  /** 从正式版本打开时返回该绑定及其上游入口。 */
  version?: {
    /** 原生效版本的绑定编号。 */
    bindingId: string;
    /** 打开该版本之前的业务入口。 */
    origin: EffectiveVersionOrigin | null;
  };
};

/**
 * 从发布结果查看生效版本时保留原任务及其列表查询。
 */
export type PublishedVersionReturn = {
  /** 原任务在当前来源下的稳定编号。 */
  taskId: string;
  /** 原任务的完整查询上下文。 */
  search: string;
};

/**
 * 进入独立版本页时留存的列表表体滚动位置。
 */
export type EffectiveVersionListPosition = {
  /** 表体纵向偏移。 */
  top: number;
  /** 表体横向偏移。 */
  left: number;
};

/** 正式版本可由列表或发布结果进入，回看修订后沿原入口返回。 */
export type EffectiveVersionOrigin = {
  /** 来自发布结果时记录原任务。 */
  publishedVersionReturn?: PublishedVersionReturn;
  /** 来自当前生效时记录列表位置。 */
  effectiveVersionPosition?: EffectiveVersionListPosition;
  /** 由文档修订返回时恢复原按钮。 */
  effectiveVersionFocus?: string;
};

/** 当前及历史正式版本的数据状态与界面标签。 */
export const versionAvailabilityLabels = {
  AVAILABLE: '正常',
  PAUSED: '暂停',
  WITHDRAWN: '已撤下',
  SOURCE_UNAVAILABLE: '来源不可用',
  MODEL_UNAVAILABLE: '向量模型不可用',
  REVIEW_REQUIRED: '受限，待复核',
  UNVERIFIED: '待核实',
  SUPERSEDED: '历史版本',
} as const;

/**
 * 题单、候选建议及任务补题共用文档确认身份，不包含文档正文。
 */
export type DocumentChoice = {
  /** 同源文档编号。 */
  id: string;
  /** 确认时的文档标题。 */
  title: string;
  /** 绑定治理依据的确切确认修订。 */
  revisionId: string;
};

/**
 * 从历史正文查看文档级题单时的返回位置，不参与题目依据绑定。
 */
export type DocumentTestReturn = {
  /** 进入题单时已核实的数据源。 */
  source: string;
  /** 历史修订所属的文档。 */
  documentId: string;
  /** 返回正文时读取的确切修订。 */
  revisionId: string;
  /** 修订记录中用于展示的文档内版本号。 */
  number?: number;
  /** 文档原有的列表、概览或发布入口。 */
  state: unknown;
};

/**
 * 补题后返回原发布任务，并保留进入任务前的发布列表查询。
 */
export type ReleaseTestReturn = {
  /** 原发布任务编号。 */
  taskId: string;
  /** 任务原有的来源、查询和分页参数。 */
  search: string;
  /** 该任务当前要补题的文档与确认修订。 */
  document: DocumentChoice;
};

/**
 * 发布任务在构建受理前没有固定候选。
 */
export type ReleaseTask = {
  /** 准备任务的稳定身份。 */
  id: string;
  /** 第一次构建受理后关联的候选编号。 */
  candidateId: string | null;
  /** 选择确认修订时的文档名称。 */
  title: string;
  /** 按任务真实归属定位文档。 */
  documentId: string;
  /** 依据的正式绑定，首版为空。 */
  baseBindingId: string | null;
  /** 固定正文及治理引用。 */
  documentRevisionId: string;
  /** 固定输入的服务端摘要，候选冻结前为空。 */
  fingerprint: string | null;
  /** 聚合并发版本。 */
  version: number;
  /** 当前持久业务阶段。 */
  status:
    | 'PREPARED'
    | 'BUILDING'
    | 'BUILD_FAILED'
    | 'READY_FOR_VALIDATION'
    | 'VALIDATING'
    | 'AWAITING_JUDGMENT'
    | 'VALIDATION_FAILED'
    | 'VALIDATION_ERROR'
    | 'READY_TO_PUBLISH'
    | 'PUBLISH_RECONCILE'
    | 'PUBLISHED'
    | 'CANCELED';
  /** 任务创建成功时间。 */
  createdAt: string;
};

/** 只报告已经实现且可回读的发布阶段。 */
export const releaseStates: Record<ReleaseTask['status'], string> = {
  PREPARED: '准备中',
  BUILDING: '构建中',
  BUILD_FAILED: '构建失败',
  READY_FOR_VALIDATION: '待验证',
  VALIDATING: '验证中',
  AWAITING_JUDGMENT: '待裁定',
  VALIDATION_FAILED: '验证未通过',
  VALIDATION_ERROR: '执行异常',
  READY_TO_PUBLISH: '待发布',
  PUBLISH_RECONCILE: '结果待核实',
  PUBLISHED: '已发布',
  CANCELED: '已取消',
};

/** 知识引用还包括具备正式审核修订的关联与指标。 */
type KnowledgeTarget = Omit<Target, 'kind'> & {
  /** 可绑定到章节的表、字段、关联或指标类别。 */
  kind: Target['kind'] | 'RELATION' | 'METRIC';
};

/** 已确认的稳定事实，可用于当前文档的新修订。 */
export type KnowledgeFact = {
  /** 归属表及稳定目标。 */
  target: KnowledgeTarget;
  /** 确切确认内容编号。 */
  revisionId: string;
  /** 已确认事实的当前可读名称。 */
  label: string;
};

/** 选择器保留当前受限状态。 */
export type FactOption = {
  /** 对应当前目录目标。 */
  target: KnowledgeTarget;
  /** 可直接选择的确认。 */
  fact: KnowledgeFact | null;
  /** 当前复核或查看限制。 */
  unavailableReason: string | null;
};

/** 有顺序的知识正文。 */
export type KnowledgeContent = {
  /** 业务事项名。 */
  title: string;
  /** 文档用途与实际边界。 */
  purpose: string;
  /** 不适用条件。 */
  exclusions: string;
  /** 代表性问题。 */
  questions: string[];
  /** 人工可编辑的各节内容。 */
  sections: {
    /** 章节显示标题。 */
    title: string;
    /** 该节可编辑的正文。 */
    body: string;
    /** 仅在后台修订中保留的手工稿，不进入正式检索。 */
    editorNote?: string;
  }[];
};

/** 知识文档的稳定身份和实际指针。 */
export type KnowledgeRow = {
  /** 稳定文档编号。 */
  id: string;
  /** 当前标题。 */
  title: string;
  /** 写操作使用的当前聚合版本。 */
  version: number;
  /** 当前待用正文及已确认正文编号。 */
  headRevisionId: string;
  /** 已确认的确切修订。 */
  confirmedRevisionId: string | null;
  /** 实际办理状态。 */
  state: 'DRAFT' | 'CONFIRMED' | 'REVIEW';
  /** 确认实际时间。 */
  confirmedAt: string | null;
};

/** 文档详情供内容、来源和历史共用。 */
export type KnowledgeDocument = {
  /** 文档的当前状态。 */
  document: KnowledgeRow;
  /** 当前查看的实际正文修订。 */
  revisionId: string;
  /** 固定正文。 */
  content: KnowledgeContent;
  /** 文档级显式引用，与章节事实依赖分开回看。 */
  requiredDocuments: {
    /** 本修订依赖的文档编号。 */
    id: string;
    /** 被引用的文档标题。 */
    title: string;
  }[];
  /** 当前修订的对应依据。 */
  references: {
    /** 引用所在的章节位置。 */
    sectionIndex: number;
    /** 被引用的治理对象。 */
    target: KnowledgeTarget;
    /** 文档固定使用的治理修订编号。 */
    factRevisionId: string;
    /** 是否已选为本节依据。 */
    selected: boolean;
    /** 供办理人核对的依据名称。 */
    label: string;
  }[];
  /** 不可变修订。 */
  history: {
    /** 可独立回看的历史修订编号。 */
    id: string;
    /** 文档内的修订序号。 */
    number: number;
    /** 该修订创建时间。 */
    createdAt: string;
  }[];
};

/** 与后台通用审核词汇一致。 */
export const documentStates = {
  DRAFT: '草稿',
  CONFIRMED: '已确认',
  REVIEW: '待复核',
};
