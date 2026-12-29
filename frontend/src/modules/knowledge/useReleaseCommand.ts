import { useMutation } from '@tanstack/react-query';
import { useLayoutEffect, useRef, useState } from 'react';
import { api, ApiError, mutation, queryString } from '../../shared/api';

/** 当前用户、源和目标下恢复的写入命令。 */
type Attempt<T> = {
  /** 只用于防重和查询原命令。 */
  command: string;
  /** 请求前固定的非秘密输入。 */
  body: T;
};

/**
 * 创造候选和构建共用提交恢复。每种动作保留自己的目标及类型校验。
 */
export function useReleaseCommand<T extends object>({
  key,
  path,
  parse,
  committed,
  conflict,
  beforeWrite,
  operationCode = 'releases.build',
}: {
  /** 按执行者和业务对象划分的本标签页存储位置。 */
  key: string;
  /** 当前动作的真实服务路径。 */
  path: string;
  /** 只恢复当前动作能理解的类型化原始输入。 */
  parse: (body: object) => T | undefined;
  /** 已确认落库后回读当前页面。 */
  committed: (targetId: string) => Promise<unknown>;
  /** 真实依赖或版本改变时刷新当前页面。 */
  conflict: () => void;
  /** 真正发送写入前记录页面操作上下文。 */
  beforeWrite?: () => void;
  /** 不同权限动作只核实该动作的原回执。 */
  operationCode?: string;
}) {
  const [saved, setSaved] = useState(() => ({ key, pending: read(key, parse) }));
  if (saved.key !== key) {
    // 同一组件切到其他版本时，先恢复新对象的命令，不能沿用旧对象的请求正文。
    setSaved({ key, pending: read(key, parse) });
  }
  const pending = saved.pending;
  const active = useRef<string | undefined>(undefined);
  useLayoutEffect(() => {
    // 原命令仍可从存储回查，离开后到达的响应不得改变新对象的页面。
    return () => {
      active.current = undefined;
    };
  }, [key]);

  const request = useMutation({
    mutationKey: ['release-command', key],
    /** 核实只读取原命令；重试始终沿用原始编号及输入。 */
    mutationFn: async ({
      attempt,
      verify,
    }: {
      /** 上次发送时保留的命令和输入。 */
      attempt: Attempt<T>;
      /** 是否仅查询原命令的处理结果。 */
      verify: boolean;
    }) => {
      if (verify) {
        // 未查到记录后仍需凭原始编号由用户显式重试。
        try {
          const status = await api<{
            /** 原发布命令当前的持久化状态。 */
            state: string;
            /** 已经完成的操作关联对象。 */
            target: {
              /** 用于回到已受理任务的目标编号。 */
              id: string;
            } | null;
          }>(`/commands/${attempt.command}?${queryString({ operationCode })}`);
          return status.state === 'COMMITTED' && status.target?.id
            ? { state: 'COMMITTED', targetId: status.target.id }
            : { state: 'PENDING' };
        } catch (error) {
          if (error instanceof ApiError && error.code === 404001) return { state: 'NOT_FOUND' };
          throw error;
        }
      }
      const receipt = await mutation(path, 'POST', attempt.body, operationCode, attempt.command);
      return { state: 'COMMITTED', targetId: receipt.targetId };
    },
    /** 以实际提交回执推动页面更新。 */
    onSuccess: async (outcome, { attempt }) => {
      if (active.current !== attempt.command || outcome.state !== 'COMMITTED' || !outcome.targetId)
        return;
      save(key);
      setSaved({ key, pending: undefined });
      await committed(outcome.targetId);
    },
    /** 明确拒绝可结束原操作，网络故障则保留原编号。 */
    onError: (error, { attempt, verify }) => {
      if (
        active.current !== attempt.command ||
        verify ||
        !(error instanceof ApiError) ||
        error.code >= 500000 ||
        error.code === 409004
      )
        return;
      save(key);
      setSaved({ key, pending: undefined });
      if ([409001, 409002, 409301, 409302].includes(error.code)) conflict();
    },
    /** 只释放本次正在核实或提交的命令。 */
    onSettled: (_outcome, _error, { attempt }) => {
      if (active.current === attempt.command) active.current = undefined;
    },
  });

  /**
   * 写入前保存恢复资料，以便刷新或返回原任务时继续核实。
   */
  function submit(body: T) {
    if (pending || request.isPending || active.current) return;
    const attempt = { command: crypto.randomUUID(), body };
    // 表单校验可能连续回调，在 React 提交下一帧前也只能生成一个命令。
    active.current = attempt.command;
    save(key, attempt);
    setSaved({ key, pending: attempt });
    beforeWrite?.();
    request.mutate({ attempt, verify: false });
  }

  const retry = request.data?.state === 'NOT_FOUND' && request.variables?.attempt === pending;
  const sending = request.isPending && request.variables?.verify === false;
  const action = sending ? '正在提交' : retry ? '重试原提交' : '核实原提交';
  const note = sending
    ? undefined
    : pending
      ? retry
        ? '暂未查到原提交记录，可以使用原操作编号重试。'
        : (request.error?.message ?? '请核实原提交结果。')
      : request.error?.message;

  /**
   * 先核实，再决定是否以原编号重送。
   */
  function resolve() {
    if (!pending || request.isPending || active.current) return;
    active.current = pending.command;
    if (retry) beforeWrite?.();
    request.mutate({ attempt: pending, verify: !retry });
  }

  return { pending, busy: request.isPending, sending, action, note, submit, resolve };
}

/**
 * 读取当前对象的原命令，兼容先前候选准备保存的同名字段。
 */
function read<T>(key: string, parse: (body: object) => T | undefined): Attempt<T> | undefined {
  try {
    const value = JSON.parse(sessionStorage.getItem(key) ?? 'null') as Record<
      string,
      unknown
    > | null;
    if (typeof value?.command !== 'string') return undefined;
    const body = parse(value.body && typeof value.body === 'object' ? value.body : value);
    return body ? { command: value.command, body } : undefined;
  } catch {
    // 浏览器禁用存储时当前页面仍可在内存核实命令。
    return undefined;
  }
}

/**
 * 仅在本标签页保存非秘密输入，读取服务端结果后删除。
 */
function save<T>(key: string, attempt?: Attempt<T>) {
  try {
    if (attempt) sessionStorage.setItem(key, JSON.stringify(attempt));
    else sessionStorage.removeItem(key);
  } catch {
    // 存储不可用时仍保留当前页的原命令。
  }
}
