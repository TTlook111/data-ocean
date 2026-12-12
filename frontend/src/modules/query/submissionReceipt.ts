import { api, queryString } from '../../shared/api';
import { isUuid } from '../../shared/uuid';
import type { QueryAccepted } from './types';

/**
 * 标签页只保留不明提交的原命令、会话和内容摘要，不存问题或结果。
 */
export type SubmissionReceipt = {
  /** 与首次提交完全相同的命令。 */
  command: string;
  /** 首问暂无会话，追问保留已核验的会话。 */
  conversationId?: string;
  /** 对原命令和请求内容计算的摘要，不能直接用来发起问数。 */
  digest: string;
};

/**
 * 账号、来源和提问所在轮次各自保留恢复入口。
 */
export function receiptKey(user: string, source: string, request: string) {
  return `dataocean:query-submit:${user}:${source}:${request || 'new'}`;
}

/**
 * 同一个命令仅能重试原内容，最终仍由服务端比较指纹。
 */
export async function submissionDigest(command: string, signature: string) {
  const bytes = new TextEncoder().encode(command + ':' + signature);
  const hash = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(hash), (byte) => byte.toString(16).padStart(2, '0')).join('');
}

/**
 * 只恢复结构完整的本地标识，不能从浏览器直接还原或执行问数。
 */
export function readReceipt(key: string): SubmissionReceipt | undefined {
  try {
    // 标签页状态可能不存在、损坏或被浏览器禁用。
    const value = JSON.parse(sessionStorage.getItem(key) ?? 'null');
    if (
      isUuid(value?.command) &&
      typeof value.digest === 'string' &&
      /^[a-f0-9]{64}$/.test(value.digest) &&
      (value.conversationId === undefined || typeof value.conversationId === 'string')
    ) {
      // 命令、问题摘要与所属会话必须同时满足回执契约。
      return value as SubmissionReceipt;
    }
  } catch {
    // 存储不可用时仍可在当前页面核实。
    return undefined;
  }
}

/**
 * 写请求发送前保存标识，迟到的旧回包不能清掉其他命令。
 */
export function saveReceipt(
  key: string,
  receipt: SubmissionReceipt | undefined,
  previous?: string,
) {
  try {
    if (receipt) {
      // 刷新发生在请求进行中也能回查。
      sessionStorage.setItem(key, JSON.stringify(receipt));
    } else if (!previous || readReceipt(key)?.command === previous) {
      // 仅主动新建或原命令已得到明确结论才清除。
      sessionStorage.removeItem(key);
    }
  } catch {
    // 存储受限时工作台内存仍保留原命令。
  }
}

/**
 * 只回查原始提交，不向服务端重发正文。当前未查到也须沿用原命令重试。
 */
export async function verifyReceipt(source: string, receipt: SubmissionReceipt) {
  const result = await api<QueryAccepted | null>(
    '/query/requests/receipt?' +
      queryString({ sourceId: source, conversationId: receipt.conversationId }),
    { command: receipt.command },
  );
  if (result !== null && !result?.id) throw new Error('暂时无法核实原提交，请重试');
  return result;
}
