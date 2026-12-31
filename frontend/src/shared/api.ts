/**
 * 服务端可披露的校验错误，供异常和表单定位共用。
 */
type FieldError = {
  /** 服务端校验失败的字段路径。 */
  field: string;
  /** 可向用户展示的纠正提示。 */
  message: string;
};

/**
 * 本次登录上下文使用的防伪请求头，退出或重新登录时清除。
 */
type CsrfToken = {
  /** 服务端指定的防伪请求头名称。 */
  headerName: string;
  /** 仅用于当前登录上下文的防伪值。 */
  token: string;
};

/**
 * 所有普通 JSON 接口使用同一返回结构。
 */
interface Envelope<T> {
  /**
   * 业务结果代码。
   */
  code: number;
  /**
   * 可披露反馈。
   */
  message: string;
  /**
   * 类型化业务数据。
   */
  data: T;
}

/**
 * 保留业务码与受控字段错误，界面不展示服务端堆栈。
 */
export class ApiError extends Error {
  /**
   * 当前业务拒绝或失败代码。
   */
  readonly code: number;

  /**
   * 服务端可定位的字段错误。
   */
  readonly fields: FieldError[];

  /**
   * 创建统一错误，不保存请求正文或秘密字段。
   */
  constructor(code: number, message: string, fields: FieldError[] = []) {
    super(message);
    this.code = code;
    this.fields = fields;
  }
}

/**
 * 仅在当前进程内保留 CSRF，登录退出后主动清除。
 */
let csrf: CsrfToken | null = null;

/**
 * 认证边界变化后重新获取服务端令牌。
 */
export function resetCsrf() {
  csrf = null;
}

/**
 * 用同源 Cookie 调用真实服务，写操作先获取当前 CSRF。
 */
export async function api<T>(
  path: string,
  options: {
    /** 默认只读，写请求另行核对防伪值。 */
    method?: string;
    /** 请求数据，表单附件沿用浏览器的分段编码。 */
    body?: unknown;
    /** 同一业务操作重试使用的幂等编号。 */
    command?: string;
    /** 页面切换或请求失效时的取消信号。 */
    signal?: AbortSignal;
    /** 当前接口所需的附加请求头。 */
    headers?: Record<string, string>;
    /** 在解析响应体前回读响应头信息。 */
    onHeaders?: (headers: Headers) => void;
  } = {},
): Promise<T> {
  const method = options.method ?? 'GET';

  const headers: Record<string, string> = { Accept: 'application/json', ...options.headers };
  if (method !== 'GET') {
    // 登录写入也受 CSRF 保护，令牌不进入 URL 或本地持久存储。
    csrf ??= await api<CsrfToken>('/auth/csrf');
    headers[csrf.headerName] = csrf.token;
  }
  const multipart = options.body instanceof FormData ? options.body : undefined;
  if (options.body !== undefined && !multipart) {
    headers['Content-Type'] = 'application/json';
  }
  if (options.command) {
    headers['Idempotency-Key'] = options.command;
  }

  let response: Response;
  try {
    // 连接和超时属于交付不明，不冒充业务拒绝，也不将浏览器技术错误直接展示。
    response = await fetch(`/api/v1${path}`, {
      method,
      credentials: 'same-origin',
      cache: 'no-store',
      signal: options.signal
        ? AbortSignal.any([options.signal, AbortSignal.timeout(30000)])
        : AbortSignal.timeout(30000),
      headers,
      body: multipart ?? (options.body === undefined ? undefined : JSON.stringify(options.body)),
    });
  } catch {
    throw new Error('服务连接暂不可用，请检查连接后重试');
  }

  let result: Envelope<T>;
  try {
    // 代理中断可能返回空正文，保留不明提交边界并给出可理解的连接反馈。
    result = await response.json();
  } catch {
    throw new Error('服务连接暂不可用，请稍后重试');
  }
  if (!result || typeof result.code !== 'number' || typeof result.message !== 'string') {
    throw new Error('服务返回暂不可用，请稍后重试');
  }
  if (!response.ok || result.code !== 200) {
    // 过期立即清除已展示的受限内容，不自动重放写请求。
    if (response.status === 401 && path !== '/auth/login' && path !== '/auth/me') {
      window.dispatchEvent(new Event('auth-expired'));
    }
    if (result.code === 403001) {
      resetCsrf();
    }
    const fields = (
      result.data as {
        /** 允许回填至表单的校验失败项。 */
        fieldErrors?: FieldError[];
      } | null
    )?.fieldErrors;
    throw new ApiError(result.code, result.message, fields);
  }
  options.onHeaders?.(response.headers);
  return result.data;
}

/**
 * 为 GET 查询构造确定参数，保留服务端字段名和多值绑定。
 */
export function queryString(values: Record<string, string | number | boolean | undefined | null>) {
  const params = new URLSearchParams();
  for (const [name, value] of Object.entries(values)) {
    // 空筛选不发送，避免枚举校验把空字符串当作真实编码。
    if (value !== undefined && value !== null && value !== '') {
      params.set(name, String(value));
    }
  }
  return params.toString();
}

/**
 * 写接口及其命令回查可以提供的稳定定位字段。
 */
export type MutationReceipt = {
  /** 本次提交编号。 */
  commandId?: string;
  /** 普通写接口或通用回执指向的业务对象。 */
  targetId?: string;
  /** 采集入口返回的任务编号。 */
  taskId?: string;
  /**
   * 调整定时采集后返回来源详情，只读取用于定位的最小信息。
   */
  source?: {
    /**
     * 实际受理变更的数据源编号。
     */
    id: string;
  };
  /** 治理生成入口返回的请求编号。 */
  requestId?: string;
  /** 可用于后续状态核对的业务版本。 */
  version?: number;
};

/**
 * 回包不明时核实原命令的提交事实，不将网络错误当作失败后重放。
 */
export async function mutation(
  path: string,
  method: string,
  body: unknown,
  operation: string,
  command: string,
): Promise<MutationReceipt> {
  try {
    return (await api<MutationReceipt | null>(path, { method, body, command })) ?? {};
  } catch (error) {
    // 明确拒绝直接反馈，命令仍在处理或响应未知时先查同一编号。
    if (error instanceof ApiError && error.code < 500000 && error.code !== 409004) {
      throw error;
    }
    const status = await api<{
      /** 原命令在平台侧的实际提交状态。 */
      state: string;
      /** 已提交命令所变更的目标，尚未确定时为空。 */
      target: {
        /** 业务操作所影响的对象编号。 */
        id: string;
        /** 该次操作产生的目标版本。 */
        version: number;
      } | null;
    }>(`/commands/${command}?${queryString({ operationCode: operation })}`).catch(() => null);
    if (status?.state === 'COMMITTED') {
      return {
        commandId: command,
        targetId: status.target?.id,
        version: status.target?.version,
      };
    }
    throw new Error('暂时无法核实提交结果，请恢复连接后再次核实此操作');
  }
}
