/**
 * 当前可选择的真实数据源。
 */
export type Source = {
  /**
   * 访问历史和提交新问数共同使用的编号。
   */
  id: string;
  /**
   * 当前账号有权回看的来源名称。
   */
  name: string;
  /**
   * 零表示允许提交，其他值为后端的阻断业务码。接口升级期间可能缺省。
   */
  askBlockedCode?: number;
  /**
   * 已准入来源新问题缺少可用模型时，显示服务端的固定阻断提示。
   */
  askBlockedReason?: string | null;
};

/**
 * 提问、澄清、回执核实与反馈复验共用的受理结果。
 */
export type QueryAccepted = {
  /**
   * 实际受理的问数轮次编号，后续按此回读执行进度和结果。
   */
  id: string;
};

/**
 * 本人在当前源的近期轮次摘要。
 */
export type Turn = {
  /** 用于回读原问和答复的轮次编号。 */
  id: string;
  /** 该轮的原始提问。 */
  question: string;
  /** 轮次当前进度或终态。 */
  state: string;
  /** 首次受理该轮的时间。 */
  createdAt: string;
};

/**
 * 左侧对话项保留其实际最近轮次入口。
 */
export type Conversation = {
  /** 承接历史和追问的对话编号。 */
  id: string;
  /** 最近列表和搜索结果共用的标题。 */
  title: string;
  /** 打开对话时默认定位的轮次编号。 */
  latestRequestId: string;
  /** 用于排列历史对话的最后更新时间。 */
  updatedAt: string;
};

/**
 * 解释的实际修订不改变查询状态或结果。
 */
export type Explanation = {
  /** 结果说明的生成修订号。 */
  revision: number;
  /** 该修订当前的生成状态。 */
  status:
    'QUEUED' | 'GENERATING' | 'COMPLETED' | 'FAILED' | 'STOPPED' | 'UNAVAILABLE' | 'NOT_GENERATED';
  /**
   * 后端返回的当前生成限制。
   */
  blockedReason?: string | null;
  /** 已生成的可见说明，尚未交付时为空。 */
  text: string | null;
};

/** 限量结果带有服务端实际查询时间序列标识。 */
export type QueryResult = {
  /** 按交付顺序排列的列定义。 */
  columns: {
    /** 判断维度、数值和日期语义的列名。 */
    name: string;
    /** 表格和导出使用的业务列名。 */
    label: string;
  }[];
  /** 按列顺序返回的显示值，空值与数值零分开保留。 */
  rows: (string | null)[][];
  /** 实际结果是否超过交付上限。 */
  truncated: boolean;
  /** 结果数值采用的业务单位。 */
  unit: string;
  /** 本轮使用的统计范围和口径。 */
  scope: string;
  /** 源数据的可信更新时间，无法核实时为空。 */
  dataUpdatedAt: string | null;
  /** 服务端确认的趋势日期范围，普通明细无此标记。 */
  series?: {
    /** 趋势统计的起始日期。 */
    start: string;
    /** 趋势统计的截止日期。 */
    end: string;
  } | null;
};

/**
 * 查询实际结果与同版依据。未获权限时服务端省略 SQL。
 */
export interface Snapshot extends Turn {
  /** 服务端对当前已核权版本的标识，旧版详情可缺省。 */
  readVersion?: string;
  /** 持续固定的单一来源。 */
  sourceId: string;
  /** 同一个问题下的缺项补充。 */
  supplement: string | null;
  /** 请求与实际数据库执行的状态分别记录。 */
  executionState: string;
  /** 技术故障时当前账号可见的阶段与原因。 */
  failureDetail?: string | null;
  /** 当前是否在核实停止。 */
  cancelRequested: boolean;
  /** 模型确认的缺项。 */
  clarification: string | null;
  /** 已答复的追问和本次答复。旧快照仅提供单个补充。 */
  clarifications?: {
    /** 依据当前权限可见的追问。 */
    prompt: string | null;
    /** 仅本次补充原文。 */
    answer: string;
  }[];
  /** 服务端限量结果及实际查询口径。 */
  result: QueryResult | null;
  /** 授权回读的正式章节原文，与可导出数据隔离。 */
  knowledge?: string | null;
  /** 查阅获准的正式知识章节或查询依据。 */
  evidence: {
    /** 本轮实际引用的文档标题。 */
    title: string;
    /** 命中时的文档修订序号。 */
    revision: number;
    /** 回看发布依据所用的确切修订编号。 */
    revisionId: string;
    /** 检索命中的片段序号。 */
    fragment: number;
  } | null;
  /** 可审阅校验后的 SQL 模板。 */
  sql: string | null;
  /** 业务数据库实际派发时间，尚未执行时为空。 */
  executedAt: string | null;
  /** 当前状态的更新时间，用于过滤晚到的推送。 */
  updatedAt: string;
  /** 本轮所属的同源业务对话。 */
  conversationId: string;
  /** 调度重新接管的真实代次。 */
  runVersion: number;
  /** 已交付结果的当前解释修订。 */
  explanation: Explanation | null;
  /** 已交付且仍获准回看的回答评价身份。 */
  answerRef: {
    /** 提交评价时引用的回答编号。 */
    answerId: string;
    /** 评价对应的原回答修订号。 */
    answerRevision: number;
  } | null;
}
