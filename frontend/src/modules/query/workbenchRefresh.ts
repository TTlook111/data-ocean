import type { QueryClient } from '@tanstack/react-query';
import type { RefObject } from 'react';
import { api, queryString } from '../../shared/api';
import { pollHeaders } from '../../shared/polling';
import type { Snapshot, Source } from './types';

/**
 * 联合核对暂未完成，缓存已收起正文，发送仍需等待原轮次状态。
 */
export const TURN_UNVERIFIED = 'unverified';

/**
 * 轮次缓存可保存正式快照、确认不可读的空值，或暂未核实标记。
 */
export type TurnRead = Snapshot | null | typeof TURN_UNVERIFIED;

/**
 * 正文、进度和操作入口只消费正式轮次快照。
 */
export function turnSnapshot(read?: TurnRead) {
  return read && read !== TURN_UNVERIFIED ? read : undefined;
}

/**
 * 可见窗口只保存来源、会话及轮次身份。首次读取和主动导出仍取正式详情。
 */
export type ReadWindow = {
  /** 选中轮次所属来源与会话。 */
  source: string;
  /** 当前会话编号，首轮尚未受理时可缺省。 */
  conversation?: string;
  /** 当前轮次始终在首位，随后是已展开的历史轮次。 */
  ids: string[];
  /** 已展示单值、说明仍在处理中时沿用较短的核权周期。 */
  explaining: boolean;
};

/**
 * 服务端只返回仍可读轮次的元数据。
 */
type ReadCheck = {
  /** 当前仍可回看的来源列表。 */
  sources: Source[];
  /** 通过本轮授权核对的可见轮次。 */
  turns: {
    /** 被核验的轮次编号。 */
    id: string;
    /** 可用于决定是否回读详情的版本。 */
    readVersion: string;
    /** 原结果是否仍可读取。 */
    liveResult: boolean;
    /** 当前是否允许查看该轮 SQL。 */
    sqlVisible: boolean;
  }[];
};

/**
 * 一次刷新同时核对来源和可见轮次。只有变化或刚恢复资格的轮次才重新取正文。
 */
export async function refreshWorkbench(
  cache: QueryClient,
  windowRef: RefObject<ReadWindow | null>,
  signal: AbortSignal,
) {
  const scope = windowRef.current;
  if (!scope) {
    // 没有打开轮次时也会定期复核来源权限，不能仅因工作台保持打开就续期。
    return api<Source[]>('/query/sources', { signal, headers: pollHeaders });
  }
  const query = queryString({
    sourceId: scope.source,
    conversationId: scope.conversation,
    ids: scope.ids.join(','),
  });
  const started = new Map(
    scope.ids.map((id) => [id, cache.getQueryData(turnKey(scope.source, id))]),
  );
  let check: ReadCheck;
  try {
    // 只回送成功读到的快照版本。核对失败、被撤下或首次读取的轮次由服务端重新检查内容。
    const known = scope.ids.flatMap((id) => {
      const state = cache.getQueryState<TurnRead>(turnKey(scope.source, id));
      const version = turnSnapshot(state?.data)?.readVersion;
      return state?.status === 'success' && version ? [version] : [];
    });
    check = await api<ReadCheck>('/query/workbench/refresh?' + query, {
      signal,
      headers: known.length ? { 'X-Query-Read-Versions': known.join(',') } : undefined,
    });
    if (
      !Array.isArray(check?.sources) ||
      !Array.isArray(check.turns) ||
      check.turns.some(
        (turn) =>
          !turn ||
          typeof turn.id !== 'string' ||
          typeof turn.readVersion !== 'string' ||
          !turn.readVersion ||
          typeof turn.liveResult !== 'boolean' ||
          typeof turn.sqlVisible !== 'boolean',
      )
    ) {
      throw new Error('暂时无法核对当前问答');
    }
  } catch (failure) {
    if (
      !signal.aborted &&
      windowRef.current?.source === scope.source &&
      windowRef.current.ids[0] === scope.ids[0] &&
      windowRef.current.conversation === scope.conversation
    ) {
      // 联合校验失败时也撤下受保护缓存，恢复来源资格后必须重新取得合法快照。
      for (const id of scope.ids) {
        if (windowRef.current.ids.includes(id)) clearTurn(cache, scope.source, id, TURN_UNVERIFIED);
      }
    }
    throw failure;
  }
  const visible = windowRef.current;
  if (
    !signal.aborted &&
    visible &&
    visible.source === scope.source &&
    visible.ids[0] === scope.ids[0] &&
    visible.conversation === scope.conversation
  ) {
    const allowed = new Map(check.turns.map((turn) => [turn.id, turn]));
    for (const id of scope.ids) {
      // 切换会话或收起窗口后的迟到回包不更新已经离开的轮次。
      if (!visible.ids.includes(id)) continue;
      const queryKey = turnKey(scope.source, id);
      const current = cache.getQueryState<TurnRead>(queryKey);
      if (!current) continue;
      const verified = allowed.get(id);
      if (!verified) {
        // 先取消旧详情以阻止迟到回包，随后清除答案、SQL、说明及操作入口。
        clearTurn(cache, scope.source, id, null);
        continue;
      }
      const row = turnSnapshot(current.data);
      if (row?.readVersion === verified.readVersion && current.status === 'success') continue;
      if (row && ((!verified.liveResult && row.result) || (!verified.sqlVisible && row.sql))) {
        // 先收回过期结果或 SQL，再读改变后的快照，回读不扩大当前可见性。
        void cache.cancelQueries({ queryKey, exact: true }, { revert: false });
        cache.setQueryData(
          queryKey,
          verified.liveResult
            ? { ...row, sql: null }
            : {
                ...row,
                result: null,
                sql: null,
                evidence: null,
                explanation: null,
                answerRef: null,
              },
        );
      } else if (row && current.status === 'success' && started.get(id) !== row) {
        // 同次核对期间已读到较新快照或 SSE 答复，旧版本提示不触发重复回读。
        continue;
      }
      // 同一轮已有回读时复用它，慢响应不会被下一次普通校验反复打断。
      void cache.invalidateQueries({ queryKey, exact: true }, { cancelRefetch: false });
    }
  }
  return check.sources;
}

/**
 * 作废该轮正在返回的读取，同时从缓存移除先前获准的受限内容。
 */
function clearTurn(
  cache: QueryClient,
  source: string,
  id: string,
  replacement: null | typeof TURN_UNVERIFIED,
) {
  const queryKey = turnKey(source, id);
  const state = cache.getQueryState(queryKey);
  if (!state) return;
  if (state.fetchStatus !== 'idle') {
    void cache.cancelQueries({ queryKey, exact: true }, { revert: false });
  }
  if (state.data !== replacement || state.status !== 'success') {
    // 只保留核对结论，避免把未核实当成确认不可回看。
    cache.setQueryData(queryKey, replacement);
  }
}

/**
 * 事件、批量核权和单轮详情共同定位同一份已核实的快照。
 */
export function turnKey(source: string, id: string) {
  return ['workbench-request', source, id] as const;
}
