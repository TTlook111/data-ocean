/**
 * 服务端分页结果，查询范围与总数由数据库统一计算。
 */
export interface Page<T> {
  /**
   * 当前有效页的记录。
   */
  items: T[];
  /**
   * 同一筛选范围的总数。
   */
  total: number;
  /**
   * 服务端校正后的页码，从 1 开始。
   */
  pageNum: number;
  /**
   * 实际每页条数。
   */
  pageSize: number;
}

/**
 * 浏览器仅保存当前显示身份，授权始终由服务端重核。
 */
export interface Session {
  /**
   * 当前登录人员。
   */
  userId: string;
  /**
   * 稳定登录名。
   */
  username: string;
  /**
   * 当前姓名。
   */
  displayName: string;
  /**
   * 人员资料修订。
   */
  version: number;
  /**
   * 是否只能进行首次或重置后改密。
   */
  mustChangePassword: boolean;
  /**
   * 当前功能使用代码，受限身份时为空。
   */
  permissionCodes: string[];
  /**
   * 当前配置安全修订，仅作界面刷新依据。
   */
  securityVersion: string;
}

/**
 * 核对弹窗中的可披露字段差异。
 */
export interface Change {
  /**
   * 字段业务编码。
   */
  field: string;
  /**
   * 面向用户的字段名称。
   */
  label: string;
  /**
   * 变更前的安全摘要。
   */
  before: string | null;
  /**
   * 变更后的安全摘要。
   */
  after: string | null;
}

/**
 * 服务端绑定完整提案的影响核对结果。
 */
export interface Preview {
  /**
   * 本次动作编码。
   */
  action: string;
  /**
   * 服务端签名的核对凭据。
   */
  reviewToken: string;
  /**
   * 目标及实际变化。
   */
  changes: Change[];
  /**
   * 必要危险后果或恢复边界。
   */
  warnings: string[];
  /**
   * 按实际范围计算的受影响对象数量。
   */
  affected: {
    /**
     * 影响对象的类别代码。
     */
    kind: string;
    /**
     * 同一类别内受影响的对象数。
     */
    count: number;
  }[];
}
