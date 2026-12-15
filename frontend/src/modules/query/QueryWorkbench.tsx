import {
  ArrowUpOutlined,
  DatabaseOutlined,
  EditOutlined,
  ExclamationCircleFilled,
  LogoutOutlined,
  ReloadOutlined,
  RightOutlined,
  SearchOutlined,
  StopOutlined,
  AppstoreOutlined,
  BellOutlined,
} from '@ant-design/icons';
import { useInfiniteQuery, useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Button, Empty, Input, Select, Spin, type RefSelectProps } from 'antd';
import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { useNavigate, useNavigationType, useSearchParams } from 'react-router';
import { api, ApiError, queryString } from '../../shared/api';
import { ActionMenuButton } from '../../shared/ActionMenuButton';
import { LoadingStatus } from '../../shared/LoadingIndicator';
import { allowed } from '../../shared/session';
import { isUuid } from '../../shared/uuid';
import { useFirstSourceRegistration } from '../datasource/useFirstSourceRegistration';
import type { Page, Session } from '../../shared/contracts';
import { downloadChart, downloadResult } from './download';
import { activeState, explaining } from './QueryAnswer';
import { FeedbackInbox } from './FeedbackNotices';
import { QueryIconButton } from './QueryIconButton';
import { useQueryDrafts } from './useQueryDrafts';
import {
  HistoricalQueryTurn,
  QueryProgress,
  QueryTurn,
  queryTurnHidden,
  queryTurnOptions,
} from './QueryTurn';
import { subscribeQueryProgress } from './workbenchStream';
import {
  readReceipt,
  receiptKey,
  saveReceipt,
  submissionDigest,
  verifyReceipt,
  type SubmissionReceipt,
} from './submissionReceipt';
import {
  refreshWorkbench,
  TURN_UNVERIFIED,
  turnSnapshot,
  type ReadWindow,
} from './workbenchRefresh';
import type { Conversation, Explanation, QueryAccepted, Turn } from './types';
import styles from './query.module.css';

/** 轮次正文分批读取，长期会话不会一次加载全部结果表格。 */
const HISTORY_BATCH = 5;
// 会话摘要和联合核验都只接受最近四十轮。
const HISTORY_LIMIT = 40;
// 与后端新问题、追问和补充条件的长度限制一致。
const QUESTION_LIMIT = 600;

/**
 * 原有问题理解节点或内部问数客户端不可用。
 */
const QUERY_INTENT_UNAVAILABLE = 409405;

/**
 * 该来源需要的其他模型节点缺少可用配置。
 */
const QUERY_REQUIRED_NODE_UNAVAILABLE = 409406;

/**
 * 模型配置阻断只针对新问题，原轮补充仍使用已固定的运行资格。
 */
function isModelConfigurationBlock(code?: number) {
  return code === QUERY_INTENT_UNAVAILABLE || code === QUERY_REQUIRED_NODE_UNAVAILABLE;
}

/**
 * 输入区内一次操作失败的反馈。
 */
type QueryMessage = {
  /**
   * 发起操作的来源与轮次，切换后不展示原提示。
   */
  context: string;
  /**
   * 可直接显示的失败原因。
   */
  text: string;
  /**
   * 用于提供对应处理动作的业务码。
   */
  code?: number;
};

/**
 * 当前提交的界面反馈，从原输入轮次跟随受理回执到新轮次。
 */
type QuerySubmission = {
  /** 发送动作发起时的来源与轮次。 */
  context: string;
  /** 仅主动发送时有可信的原问题，核实回执不能用当前草稿代替。 */
  question?: string;
  /** 缺项补充留在当前轮次，新问题在对话末尾预览。 */
  clarification: boolean;
  /** 受理回执中的目标轮次。路由切换前同时保留发起位置。 */
  acceptedContext?: string;
  /** 目标轮次已可见时，浏览器回退不再显示发起位置的临时问题。 */
  entered?: boolean;
};

/**
 * 恢复本标签页中同一用户同一轮次尚未核实的命令编号。
 */
function readExplanationCommand(storageKey: string) {
  try {
    const command = sessionStorage.getItem(storageKey);
    return isUuid(command) ? command : null;
  } catch {
    // 浏览器禁用存储时，当前页面仍可从内存恢复。
    return null;
  }
}

/**
 * 只存命令编号。收到了受理回执后清除当前轮次的恢复记录。
 */
function saveExplanationCommand(storageKey: string, command?: string) {
  try {
    if (command) {
      // 记录与本轮接口请求相同的命令编号。
      sessionStorage.setItem(storageKey, command);
    } else {
      // 收到当前编号的确认后清理对应恢复记录。
      sessionStorage.removeItem(storageKey);
    }
  } catch {
    // 存储不可用时保留内存中的原编号。
  }
}

/**
 * 本人问数来源确认为空后，只展示当前账号能使用的下一步。
 */
function EmptySourceAction({
  session,
}: {
  /** 当前登录用户的功能权限，用于选择可办理的入口。 */
  session: Session;
}) {
  const navigate = useNavigate();
  const { registry, checking, firstSource } = useFirstSourceRegistration(session);
  if (registry.isEnabled) {
    // 首次核对期间不先给出个人入口，以免回包后替换用户正要点击的操作。
    if (checking) {
      return <LoadingStatus>正在核对数据源接入情况</LoadingStatus>;
    }
    const accessDenied =
      registry.error instanceof ApiError && Math.floor(registry.error.code / 1000) === 403;
    if (registry.isError && !accessDenied) {
      // 管理列表暂时读不出时允许重试；若管理权限已收回，则继续按个人权限分流。
      return (
        <Button loading={registry.isFetching} onClick={() => void registry.refetch()}>
          重试核对接入情况
        </Button>
      );
    }
    if (firstSource) {
      // 未过滤的管理列表确认为零，才引导接入第一个数据源。
      return <Button onClick={() => navigate('/datasources')}>前往数据源管理</Button>;
    }
  }
  if (allowed(session, 'my-access.view')) {
    // 沿用个人访问范围页面已有的授权回看和申请入口。
    return <Button onClick={() => navigate('/my-access')}>查看我的访问范围</Button>;
  }
  return <>请联系管理员确认你的数据访问范围。</>;
}

/**
 * 桌面问数工作台，使用独立工作区维持原型的历史、来源和对话层次。
 */
export function QueryWorkbench({
  session,
  department,
  onBack,
  onLogout,
  loggingOut,
}: {
  /** 当前登录态提供可操作的问数功能。 */
  session: Session;
  /** 来自登录用户本人的实际主部门。 */
  department?: string;
  /** 从账号菜单进入首个可访问的后台入口。 */
  onBack: () => void;
  /** 注销同一正式登录会话。 */
  onLogout: () => void;
  /** 避免重复提交退出。 */
  loggingOut: boolean;
}) {
  const [params, setParams] = useSearchParams();
  const navigationType = useNavigationType();
  const cache = useQueryClient();
  const [search, setSearch] = useState('');
  const [showSearch, setShowSearch] = useState(false);
  const [showNotices, setShowNotices] = useState(false);
  const [sending, setSending] = useState(false);
  const [submission, setSubmission] = useState<QuerySubmission>();
  const [message, setMessage] = useState<QueryMessage>();
  const [sourcePickerOpen, setSourcePickerOpen] = useState(false);
  const [historyWindow, setHistoryWindow] = useState<{
    /** 当前来源与选中的轮次。 */
    context: string;
    /** 手动展开的较早轮次数。 */
    before: number;
    /** 手动展开的后续轮次数。 */
    after: number;
    /** 追问交接只保留已核验的会话及可见编号，历史正文仍由原轮次独立核权。 */
    history?: {
      /** 提交时可回看的会话。 */
      conversationId: string;
      /** 当前已展开的轮次，按对话时间正序排列。 */
      ids: string[];
    };
  }>({ context: '', before: 0, after: 0 });
  // 记住当前轮次已经核实的会话编号，轮次正文撤下后也能定位原会话。
  const [lastReadable, setLastReadable] = useState<{
    /** 核验时选中的来源和轮次。 */
    context: string;
    /** 该轮所属的已核实对话。 */
    conversationId: string;
  }>();
  const pending = useRef<{
    /** 待提交内容的签名。 */
    signature: string;
    /** 相同输入重试时沿用的原始命令。 */
    key: string;
  } | null>(null);
  const explainCommands = useRef(
    new Map<
      string,
      {
        /** 每轮说明独立保留的命令编号。 */
        key: string;
        /** 当前命令是否正在发送。 */
        sending: boolean;
      }
    >(),
  );
  const draftRef = useRef<HTMLTextAreaElement>(null);
  const sourcePickerRef = useRef<RefSelectProps>(null);
  const messageId = useId();
  const countId = useId();
  const transcriptRef = useRef<HTMLElement>(null);
  const earlierHistoryRef = useRef<HTMLDivElement>(null);
  const currentTurnRef = useRef<HTMLDivElement>(null);
  const pendingTurnRef = useRef<HTMLDivElement>(null);
  const animatedResult = useRef<string>(undefined);
  const readWindow = useRef<ReadWindow | null>(null);
  const [connectedStream, setConnectedStream] = useState<string | null>(null);
  const mayView = session.permissionCodes.includes('query.view');
  const access = useQuery({
    queryKey: ['workbench-sources', session.userId],
    queryFn: ({ signal }) => refreshWorkbench(cache, readWindow, signal),
    enabled: mayView,
    refetchInterval: () => (readWindow.current?.explaining ? 1800 : 4000),
    refetchOnWindowFocus: 'always',
    networkMode: 'always',
    retry: false,
  });
  const sources = access.isError ? [] : (access.data ?? []);
  const mayAsk = mayView && session.permissionCodes.includes('query.ask');
  const askSources = sources.filter((item) => mayAsk && !item.askBlockedCode);
  const requestedSource = params.get('source') ?? '';
  const id = params.get('request') ?? '';
  const requestedConversation = params.get('conversation');
  const source =
    requestedSource || (id ? sources[0]?.id : askSources[0]?.id) || sources[0]?.id || '';
  const selectedSource = sources.find((item) => item.id === source);
  const sourceAvailable = mayView && Boolean(selectedSource);
  const canAskSource = mayAsk && sourceAvailable && !selectedSource?.askBlockedCode;
  const context = `${source}/${id}`;
  // 每个原提问位置独立恢复。刷新只显示核实入口，不自动发送任何问题。
  const storageKey = receiptKey(session.userId, source, id);
  const [saved, setSaved] = useState(() => ({ key: storageKey, receipt: readReceipt(storageKey) }));
  if (saved.key !== storageKey) {
    // 切源或切换对话时，旧页面的回执只属于原位置。
    setSaved({ key: storageKey, receipt: readReceipt(storageKey) });
  }
  const receipt = saved.key === storageKey && sourceAvailable && mayAsk ? saved.receipt : undefined;
  const blockedCode = mayAsk ? selectedSource?.askBlockedCode : undefined;
  // 只有服务端明确提供提交资格时才标记分组，历史入口仍使用同一个选择器。
  const sourceOptions = sources.every((item) => item.askBlockedCode !== undefined)
    ? [
        {
          label: '可问数',
          options: askSources.map((item) => ({ label: item.name, value: item.id })),
        },
        {
          label: '仅回看历史',
          options: sources
            .filter((item) => !mayAsk || item.askBlockedCode)
            .map((item) => ({ label: item.name, value: item.id })),
        },
      ].filter((group) => group.options.length > 0)
    : sources.map((item) => ({ label: item.name, value: item.id }));
  const visibleContext = useRef<string | null>(context);
  useEffect(() => {
    if (!requestedSource && source && !id) {
      // 首次优先进入可问数来源，轮询更新时保留当前来源和输入。
      setParams(queryString({ source }), { replace: true });
    }
  }, [id, requestedSource, setParams, source]);
  useLayoutEffect(() => {
    // 浏览器回退及直接改址也会更新晚到回执的适用范围。
    visibleContext.current = context;
    return () => {
      // 原页面卸载后，未完成的请求只能核对原轮次，不能替新页面申请修订。
      visibleContext.current = null;
    };
  }, [context]);
  const { draft, draftCommand, changeDraft, confirmDiscard, dialogs } = useQueryDrafts(context);

  // 历史和结果共享数据源资格，已知失权时立即清除旧答案显示。
  const history = useQuery({
    queryKey: ['workbench-history', source],
    queryFn: () => api<Conversation[]>('/query/conversations?' + queryString({ sourceId: source })),
    enabled: sourceAvailable,
    retry: false,
  });
  // 搜索与最近导航分开，换词后取消旧读取，清空后立即恢复最近列表。
  const keyword = showSearch ? search.trim() : '';
  const matches = useInfiniteQuery({
    queryKey: ['workbench-history', source, 'search', keyword],
    enabled: sourceAvailable && Boolean(keyword),
    initialPageParam: 1,
    queryFn: ({ pageParam, signal }) =>
      api<Page<Conversation>>(
        '/query/conversations/search?' +
          queryString({ sourceId: source, keyword, pageNum: pageParam, pageSize: 40 }),
        { signal },
      ),
    getNextPageParam: ({ pageNum, pageSize, total }) =>
      pageNum * pageSize < total ? pageNum + 1 : undefined,
    gcTime: 0,
    retry: false,
  });
  // 同一会话在翻页期间可能被更新；导航只保留一份最新定位。
  const found = matches.isSuccess
    ? [
        ...new Map(
          matches.data.pages.flatMap((page) => page.items.map((item) => [item.id, item] as const)),
        ).values(),
      ]
    : [];
  const recent = history.isSuccess ? history.data : [];
  const navigation = keyword ? [...found, ...recent] : recent;
  const detail = useQuery({
    ...queryTurnOptions(source, id),
    enabled: sourceAvailable && Boolean(id),
    // SSE 尚未就绪或断线时才按原轮次轮询，收回资格的轮次等待工作台统一核对。
    refetchInterval: ({ state }) => {
      // 未核实的缓存没有执行状态，待正式快照恢复后再决定是否轮询进度。
      const snapshot = turnSnapshot(state.data);
      return connectedStream !== context && (activeState(snapshot?.state) || explaining(snapshot))
        ? 1800
        : false;
    },
  });
  const snapshot = turnSnapshot(detail.data);
  const row =
    sourceAvailable && !detail.isError && snapshot?.sourceId === source ? snapshot : undefined;
  const unverifiedTurn = detail.data === TURN_UNVERIFIED;
  const readingTurn = detail.isPending || (unverifiedTurn && detail.isFetching);
  const hiddenTurn = queryTurnHidden(detail.error, detail.data);
  if (
    row?.conversationId &&
    (lastReadable?.context !== context || lastReadable.conversationId !== row.conversationId)
  ) {
    // 只保留本轮已核实的归属，快照内的条件和答案仍由核权流程清理。
    setLastReadable({ context, conversationId: row.conversationId });
  }
  const previousConversationId =
    lastReadable?.context === context ? lastReadable.conversationId : undefined;
  const historyConversationId = navigation.find((item) => item.latestRequestId === id)?.id;
  const knownConversationId =
    row?.conversationId ??
    (hiddenTurn && sourceAvailable ? (previousConversationId ?? historyConversationId) : undefined);
  // 地址里的编号需要先出现在当前来源的会话列表中，再用它读取轮次。
  const linkedConversationId =
    hiddenTurn && sourceAvailable && !knownConversationId
      ? navigation.find((item) => item.id === requestedConversation)?.id
      : undefined;
  // 只在本次提交被受理后衔接同一会话。刷新、浏览器回退和失权均不能凭地址恢复旧内容。
  const acceptedSubmission = navigationType !== 'POP' && submission?.acceptedContext === context;
  const loadedWindow =
    historyWindow.context === context ? historyWindow : { context, before: 0, after: 0 };
  const submittedHistory =
    sourceAvailable &&
    navigationType !== 'POP' &&
    ((acceptedSubmission && detail.isPending) ||
      row?.conversationId === loadedWindow.history?.conversationId)
      ? loadedWindow.history
      : undefined;
  const turnsConversationId =
    knownConversationId ?? linkedConversationId ?? submittedHistory?.conversationId;
  const turns = useQuery({
    queryKey: ['workbench-turns', turnsConversationId],
    queryFn: () => api<Turn[]>('/query/conversations/' + turnsConversationId + '/requests'),
    enabled: sourceAvailable && Boolean(turnsConversationId),
    retry: false,
  });
  // 刷新后只有轮次列表确认了归属，才将地址里的编号用于提交或联合核对。
  const conversationId =
    knownConversationId ??
    submittedHistory?.conversationId ??
    (turns.isSuccess && turns.data.some((turn) => turn.id === id)
      ? linkedConversationId
      : undefined);
  const startFreshInConversation =
    hiddenTurn && Boolean(conversationId) && canAskSource && selectedSource?.askBlockedCode === 0;
  const contextReady = !id || Boolean(row) || startFreshInConversation;
  const isActive = activeState(row?.state);
  const streamEligible = sourceAvailable && !detail.isError && (isActive || explaining(row));
  const streamRevision = row?.explanation?.revision ?? 1;
  const waiting = row?.state === 'WAITING';
  // 收到回执后保留原问题，等目标地址可见再切换等待文案。
  if (submission && acceptedSubmission && !submission.entered) {
    // 与路由首次显示同步交接，旧地址再次出现时不恢复提交预览。
    setSubmission({ ...submission, entered: true });
  }
  const currentSubmission =
    sourceAvailable &&
    submission &&
    (acceptedSubmission || (!submission.entered && submission.context === context))
      ? submission
      : undefined;
  // 核实原命令只有轮次编号，首读期间保留历史并只展示进度。
  const previewingQuestion = Boolean(
    currentSubmission &&
    !currentSubmission.clarification &&
    (acceptedSubmission ? detail.isPending : currentSubmission.question),
  );
  const pendingProgress = acceptedSubmission ? '正在读取查询进度' : '正在发送';
  const submittedContext =
    currentSubmission?.question && acceptedSubmission && row?.id === id ? context : undefined;

  /**
   * 只标记本次发送后首次读到的结果，后续说明和重新核权沿用现有正文。
   */
  const enterResult = useCallback(
    (result: HTMLDivElement | null) => {
      if (!result || !submittedContext || animatedResult.current === submittedContext) return;
      // 记录已出现的轮次，避免结果重新挂载时重放。
      animatedResult.current = submittedContext;
      result.dataset.resultEntry = '';
    },
    [submittedContext],
  );

  useLayoutEffect(() => {
    // 长对话中仅在提交预览首次出现时把它带入视野，阶段变化沿用当前阅读位置。
    if (previewingQuestion) {
      pendingTurnRef.current?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' });
    }
  }, [previewingQuestion]);

  // 模型重新分配只改变提交新问题的资格，澄清仍按原轮的账号、来源和固定模型校验。
  const canSubmit =
    canAskSource ||
    (waiting && mayAsk && sourceAvailable && isModelConfigurationBlock(blockedCode));
  const sourceMessage =
    isModelConfigurationBlock(blockedCode) && !waiting && !isActive
      ? { text: selectedSource?.askBlockedReason || '问数服务暂不可用', code: blockedCode }
      : undefined;
  const visibleMessage =
    message?.context === context
      ? message
      : receipt && !sending
        ? { text: '上次提交结果尚未核实', code: undefined }
        : sourceMessage;
  const modelConfigurationBlocked = isModelConfigurationBlock(visibleMessage?.code);
  const canSwitchSource =
    visibleMessage?.code === QUERY_REQUIRED_NODE_UNAVAILABLE &&
    sourceAvailable &&
    askSources.some((item) => item.id !== source);

  const turnReady = Boolean(row) && !turns.isPending;
  useLayoutEffect(() => {
    // 只在切换轮次或轮次首次可读时定位，说明和轮询更新不触发重新定位。
    const turn = currentTurnRef.current;
    const transcript = transcriptRef.current;
    const history = earlierHistoryRef.current;
    if (!turnReady || !turn || !transcript) return;
    const pendingHistory = `.${styles.historyLoading}`;
    turn.scrollIntoView?.({ block: 'start', inline: 'nearest' });
    if (!history?.querySelector(pendingHistory)) return;

    let historyHeight = history.offsetHeight;
    let scrollTop = transcript.scrollTop;
    const interaction = new AbortController();
    const observer = new ResizeObserver(() => {
      // 首批较早答复撑高时补偿位置，浏览器或用户已滚动时保留现位置。
      const newHeight = history.offsetHeight;
      if (newHeight !== historyHeight && Math.abs(transcript.scrollTop - scrollTop) < 1) {
        turn.scrollIntoView?.({ block: 'start', inline: 'nearest' });
        scrollTop = transcript.scrollTop;
      }
      historyHeight = newHeight;
      if (!history.querySelector(pendingHistory)) stop();
    });

    /**
     * 用户开始阅读或初次历史加载结束时，把滚动位置交回页面。
     */
    function stop() {
      observer.disconnect();
      interaction.abort();
    }

    // 主动滚动、点击或键盘操作以后，历史加载继续进行。
    const options = { signal: interaction.signal, passive: true };
    transcript.addEventListener('wheel', stop, options);
    transcript.addEventListener('pointerdown', stop, options);
    transcript.addEventListener('keydown', stop, options);
    observer.observe(history);
    return stop;
  }, [context, turnReady]);

  // 仅在有进度或说明待交付时订阅，完成、澄清和失权均交回可见窗口统一核对。
  useEffect(() => {
    if (!streamEligible || !id || waiting || typeof EventSource === 'undefined') return;
    return subscribeQueryProgress(
      cache,
      source,
      id,
      streamRevision,
      () => visibleContext.current === context,
      (healthy) => setConnectedStream(healthy ? context : null),
    );
  }, [cache, context, id, source, streamEligible, streamRevision, waiting]);

  /**
   * 切换源或轮次，保留已核实的会话编号以便刷新回看。
   */
  function open(
    nextSource: string,
    request?: string,
    conversation?: string,
    accepted?: QuerySubmission,
  ) {
    const nextContext = `${nextSource}/${request ?? ''}`;
    visibleContext.current = nextContext;
    setMessage(undefined);
    if (accepted && !accepted.clarification) {
      // 只在当前提交受理后退出搜索，失败时保留旧会话的定位和重试资格。
      resetSearch();
      if (row?.conversationId && row.conversationId === conversation) {
        // 交接窗口独立于发送状态，下一次发送失败也不折叠已展开的问答。
        setHistoryWindow({
          context: nextContext,
          before: 0,
          after: 0,
          history: {
            conversationId: row.conversationId,
            // 联合核验最多四十轮，给新请求预留一位。
            ids: [...earlierTurns, row.id, ...laterTurns].slice(1 - HISTORY_LIMIT),
          },
        });
      }
    }
    setSubmission(accepted && { ...accepted, acceptedContext: nextContext });
    setParams(queryString({ source: nextSource, request, conversation }));
  }

  /**
   * 新建或确认新问题已受理后退出搜索，恢复当前来源的最近对话。
   */
  function resetSearch() {
    setSearch('');
    setShowSearch(false);
  }

  /**
   * 从历史返回时恢复本来源的新问草稿。已在新问页时，再次新建才会清空当前输入。
   */
  function newQuestion() {
    // 确认期间若浏览器已切换到其他问答，原操作不再生效。
    if (visibleContext.current !== context) return;
    if (!id) {
      // 明确放弃后才清理当前草稿和原命令，其他来源或历史轮次不受影响。
      saveReceipt(storageKey, undefined);
      setSaved({ key: storageKey, receipt: undefined });
      changeDraft('');
    }
    resetSearch();
    open(source);
    draftRef.current?.focus();
  }

  /**
   * 将操作失败留在发起它的页面上下文，保留服务端的具体原因。
   */
  function showFailure(error: unknown, fallback: string) {
    if (visibleContext.current === context) {
      // 迟到的失败不覆盖其他数据源或会话里的提示。
      setMessage({
        context,
        text: error instanceof Error ? error.message : fallback,
        code: error instanceof ApiError ? error.code : undefined,
      });
    }
  }

  /**
   * 只清理收到明确回执的命令，不能覆盖其他窗口或晚到请求的新编号。
   */
  function forgetReceipt(command: string) {
    saveReceipt(storageKey, undefined, command);
    setSaved((current) =>
      current.key === storageKey && current.receipt?.command === command
        ? { key: storageKey, receipt: undefined }
        : current,
    );
  }

  /**
   * 用户主动核实只会打开原轮次，未查到时由本人决定是否重试。
   */
  async function checkSubmission() {
    if (!receipt || sending) return;
    setSending(true);
    try {
      // 复用原会话并重新核验权限，切走后不将用户带回旧对话。
      const accepted = await verifyReceipt(source, receipt);
      if (!accepted) {
        // 不能凭查询未命中自动创建新命令。
        if (visibleContext.current === context) {
          // 仅有历史查看能力时不提示当前无法操作的重试。
          setMessage({
            context,
            text: canAskSource
              ? '未查到原提交，可输入相同问题重试'
              : '未查到原提交，当前数据源暂不能提问',
          });
        }
        return;
      }
      forgetReceipt(receipt.command);
      // 核实旧命令不能抹掉用户后来改写的内容。
      if (draftCommand === receipt.command) changeDraft('');
      if (visibleContext.current === context) {
        // 原轮次不论仍在执行还是已结束，后续都走正常详情读取。
        open(source, accepted.id, receipt.conversationId ?? accepted.id, {
          context,
          clarification: false,
        });
      }
      await cache.invalidateQueries({ queryKey: ['workbench-history', source] });
      if (receipt.conversationId) {
        // 衔接原会话时列表仍挂载，主动刷新以取得刚核实的轮次。
        await cache.invalidateQueries({ queryKey: ['workbench-turns', receipt.conversationId] });
      }
    } catch (error) {
      // 授权或连接错误不会被解释成提交不存在。
      showFailure(error, '暂时无法核实原提交，请重试');
    } finally {
      // 恢复当前工作台的交互。
      setSending(false);
    }
  }

  /**
   * 原命令回包不明时，当前相同内容再次提交仍使用同一业务编号。
   */
  async function send(forceNew = false) {
    const question = forceNew ? row?.question : draft.trim();
    if (!question || !(forceNew ? canAskSource : canSubmit) || !contextReady || sending || isActive)
      return;
    const clarification = waiting && !forceNew;
    const body = clarification
      ? { answer: question }
      : {
          sourceId: source,
          question,
          previousId: row?.id,
          conversationId,
          inheritContext: !forceNew && !startFreshInConversation,
        };
    const path = clarification ? '/query/requests/' + id + '/clarifications' : '/query/requests';
    const signature = path + JSON.stringify(body);
    setMessage(undefined);
    setSending(true);
    const localSubmission = { context, question, clarification };
    setSubmission(localSubmission);
    let followedReceipt = false;
    let attempt: SubmissionReceipt | undefined;
    try {
      // 原轮澄清仍按同一轮次防重。新问、追问和明确重查使用独立的提交回执。
      let accepted: QueryAccepted | null = null;
      if (clarification) {
        // 澄清接口只允许原轮补充一次。
        if (pending.current?.signature !== signature)
          pending.current = { signature, key: crypto.randomUUID() };
      } else {
        // 新问依赖原来源和会话，重查则明确开始另一轮。
        const previous = !forceNew ? receipt : undefined;
        const command = previous?.command ?? crypto.randomUUID();
        const digest = await submissionDigest(command, signature);
        if (previous && previous.digest === digest) {
          // 相同输入先查原收据。只有明确未查到才按同一编号重试。
          accepted = await verifyReceipt(source, previous);
          attempt = previous;
        } else {
          // 用户修改内容或主动重查形成独立操作，不按问题文本全局去重。
          const next = previous ? crypto.randomUUID() : command;
          attempt = {
            command: next,
            conversationId,
            digest: previous ? await submissionDigest(next, signature) : digest,
          };
          saveReceipt(storageKey, attempt);
          setSaved({ key: storageKey, receipt: attempt });
        }
        // 受理情况未明时关联本次输入，后续编辑自动解除关联。
        if (!forceNew) changeDraft(draft, attempt.command);
      }
      accepted ??= await api<QueryAccepted>(path, {
        method: 'POST',
        command: attempt?.command ?? pending.current!.key,
        body,
      });
      if (attempt) forgetReceipt(attempt.command);
      pending.current = null;
      // 重查使用的是历史原问，只有普通提交和澄清消费了当前草稿。
      if (!forceNew) changeDraft('');
      // 已提交仍要刷新列表，只有发送方仍在原轮次时才跟随回执。
      if (visibleContext.current === context) {
        // 新会话以首轮请求编号建立，已有会话沿用提交时核实的编号。
        open(source, accepted.id, conversationId ?? accepted.id, localSubmission);
        followedReceipt = true;
      }
      await cache.invalidateQueries({ queryKey: ['workbench-history', source] });
      await cache.invalidateQueries({ queryKey: ['workbench-turns', conversationId] });
      await cache.invalidateQueries({ queryKey: ['workbench-request', source, accepted.id] });
    } catch (error) {
      showFailure(error, '暂时无法提交，请重试。');
      if (error instanceof ApiError && error.code >= 400000 && error.code < 500000) {
        // 仅写入被明确拒绝时放弃本次编号，核实失败仍保留原命令。
        if (attempt) forgetReceipt(attempt.command);
        pending.current = null;
      }
    } finally {
      // 写入和核实完成后才能再次操作。
      setSending(false);
      // 提交失败或回包时已离开当前轮次，只撤下尚未跟随回执的本地预览。
      if (!followedReceipt) {
        setSubmission((current) => (current === localSubmission ? undefined : current));
      }
    }
  }

  /**
   * 请求停止后回读实际进度，服务端最终决定是否已停止。
   */
  async function stop() {
    try {
      await api('/query/requests/' + id + '/cancel', { method: 'POST' });
      await detail.refetch();
    } catch (error) {
      showFailure(error, '暂时无法确认停止。');
    }
  }

  /**
   * 先确认回包不明的说明命令，必要时为本次点击提交新修订。
   */
  async function explainAgain() {
    const visibleRevision = row?.explanation?.revision;
    const storageKey = `dataocean:query-explanation:${session.userId}:${id}`;
    const pendingCommand = explainCommands.current.get(storageKey);
    if (!visibleRevision || pendingCommand?.sending) {
      // 说明修订尚未读取或该轮已有请求时，等待当前动作完成。
      return;
    }

    // 每个轮次各自保留未核实的命令，切换到其他轮次仍可操作。
    const command = pendingCommand ?? {
      key: readExplanationCommand(storageKey) ?? crypto.randomUUID(),
      sending: false,
    };
    explainCommands.current.set(storageKey, command);
    const path = '/query/requests/' + id + '/explanations';
    let confirmed = false;
    command.sending = true;
    saveExplanationCommand(storageKey, command.key);
    setMessage(undefined);
    try {
      // 服务端返回实际受理修订，并用当前最新状态判断能否再生成。
      const receipt = await api<Explanation>(path, {
        method: 'POST',
        command: command.key,
      });
      const storedCommand = readExplanationCommand(storageKey);
      if (
        receipt.revision <= visibleRevision &&
        !receipt.blockedReason &&
        visibleContext.current === context &&
        (storedCommand === null || storedCommand === command.key)
      ) {
        // 已看到这份旧修订的结果，本次点击需要新编号。此处也保留未确认的新编号。
        command.key = crypto.randomUUID();
        saveExplanationCommand(storageKey, command.key);
        await api<Explanation>(path, { method: 'POST', command: command.key });
      }
      confirmed = true;
    } catch (error) {
      showFailure(error, '暂时无法重试说明。');
    } finally {
      // 用原轮次的快照刷新已受理的进度，回读期间仍阻止重复点击。
      await cache.invalidateQueries({
        queryKey: queryTurnOptions(source, id).queryKey,
        exact: true,
      });
      if (confirmed) {
        // 仅清理本轮已确认的命令。
        explainCommands.current.delete(storageKey);
        if (readExplanationCommand(storageKey) === command.key) {
          // 迟到的回执不能清理重新挂载后写入的其他命令。
          saveExplanationCommand(storageKey);
        }
      }
      command.sending = false;
    }
  }

  /**
   * 重新获取可见数据后下载，失权时同步撤下当前结果。
   */
  async function exportAnswer(request: string, chart = false) {
    try {
      await (chart ? downloadChart(request) : downloadResult(request));
    } catch (error) {
      showFailure(error, '暂时无法导出本次结果。');
      await cache.invalidateQueries({
        queryKey: ['workbench-request', source, request],
        exact: true,
      });
    }
  }

  // 结果状态变动后历史摘要同步，点击历史不重复提交。
  const state = row?.state;
  useEffect(() => {
    if (state && !activeState(state)) {
      void cache.invalidateQueries({ queryKey: ['workbench-history', source] });
    }
  }, [cache, source, state]);

  const visibleConversations = keyword ? found : recent;
  const day = new Date().toDateString();
  const conversationGroups = [
    {
      label: '今天',
      items: visibleConversations.filter((item) => new Date(item.updatedAt).toDateString() === day),
    },
    {
      label: '最近',
      items: visibleConversations.filter((item) => new Date(item.updatedAt).toDateString() !== day),
    },
  ];
  const title = navigation.find((item) => item.id === conversationId)?.title || row?.question || '';
  // 轮次接口按倒序返回，从选中轮次的两侧分批读取，再按时间正序呈现。
  // 先按请求编号去重再划分窗口，同文重查仍保留不同轮次和各自的反馈。
  const conversationTurns =
    !turns.isError && sourceAvailable ? [...new Set(turns.data?.map((turn) => turn.id))] : [];
  const currentTurnIndex = conversationTurns.indexOf(id);
  const previous = currentTurnIndex < 0 ? [] : conversationTurns.slice(currentTurnIndex + 1);
  const following = currentTurnIndex < 0 ? [] : conversationTurns.slice(0, currentTurnIndex);
  // 新详情和倒序摘要可能先后到达，交接时不能把仍在核验的旧问整段卸载。
  const carryingHistory = submittedHistory && !turns.isError && (!row || currentTurnIndex < 0);
  // 从对话中部追问时，保留实际看过的编号和最新一批，其余记录按需展开。
  const retained = new Set([...previous.slice(0, HISTORY_BATCH), ...(submittedHistory?.ids ?? [])]);
  const remaining = previous.filter((request) => !retained.has(request));
  for (const request of remaining.slice(0, loadedWindow.before)) {
    // 每次只补入尚未展开的轮次，避免与原窗口重叠导致点击无变化。
    retained.add(request);
  }
  const earlierTurns = carryingHistory
    ? submittedHistory.ids.filter((request) => request !== id)
    : previous.filter((request) => retained.has(request)).reverse();
  // 交接时原来的后续轮次已包含在历史窗口内，不能重复参与联合核验。
  const laterTurns = carryingHistory
    ? []
    : following.slice(-(HISTORY_BATCH + loadedWindow.after)).reverse();
  const visibleIds = [id, ...earlierTurns, ...laterTurns].join(',');
  const pendingExplanation = explaining(row);
  useLayoutEffect(() => {
    // 可见窗口变化只更新下次核验的范围，初次展示仍从有权限的单轮详情进入。
    readWindow.current =
      sourceAvailable && id
        ? {
            source,
            conversation: conversationId,
            ids: visibleIds.split(','),
            explaining: pendingExplanation,
          }
        : null;
    return () => {
      readWindow.current = null;
    };
  }, [source, sourceAvailable, id, conversationId, visibleIds, pendingExplanation]);

  /**
   * 历史问答使用自己的原轮次编号查看、跳转和导出。
   */
  function renderHistory(items: string[]) {
    if (!conversationId) return null;
    return items.map((request) => (
      <HistoricalQueryTurn
        key={request}
        id={request}
        source={source}
        conversationId={conversationId}
        onSelect={() => open(source, request, conversationId)}
        onDownload={() => void exportAnswer(request)}
        onDownloadChart={() => void exportAnswer(request, true)}
      />
    ));
  }

  /**
   * 同一选中轮次内追加历史，切换会话后从附近轮次开始。
   */
  function moreHistory(side: 'before' | 'after') {
    setHistoryWindow({ ...loadedWindow, [side]: loadedWindow[side] + HISTORY_BATCH });
  }
  const noAccess = mayView && !access.isPending && !access.isError && !sourceAvailable;
  // 仅成功读回空列表时收起输入区；选中的旧来源失效时仍允许改选其他来源。
  const noSources = noAccess && access.data?.length === 0;
  const unavailableApi = access.error instanceof ApiError && access.error.code === 404001;
  const inaccessible =
    detail.error instanceof ApiError && detail.error.code >= 403000 && detail.error.code < 404000;

  return (
    <div className={styles.workspace}>
      {/* 草稿确认仅在当前账号的工作台内有效。 */}
      {dialogs}
      {/* 会话导航沿用既有问数原型，无全局样式覆盖。 */}
      <aside className={styles.sidebar} aria-label="问数会话">
        <div className={styles.brand}>
          <img className={styles.brandMark} src="/dataocean-mark.png" alt="" />
          DataOcean
        </div>
        <Button
          block
          className={styles.newQuestion}
          icon={<EditOutlined aria-hidden />}
          disabled={!canAskSource || isActive || sending}
          onClick={() => (id ? newQuestion() : confirmDiscard('new', newQuestion))}
        >
          新建问数
        </Button>
        <Button
          block
          type="text"
          className={styles.finder}
          icon={<SearchOutlined aria-hidden />}
          aria-expanded={showSearch}
          onClick={() => {
            // 收起搜索后不保留隐藏的筛选词。
            setShowSearch(!showSearch);
            setSearch('');
          }}
        >
          搜索对话
        </Button>
        {showSearch && (
          <Input
            value={search}
            onChange={(event) => setSearch(event.target.value)}
            allowClear
            placeholder="按问题搜索"
            aria-label="按问题搜索"
            autoFocus
          />
        )}
        <nav className={styles.history} aria-label={keyword ? '对话搜索结果' : '最近的问数'}>
          {/* 搜索异常不能冒充无匹配，也不显示上一组结果。 */}
          {sourceAvailable && keyword && matches.isPending && <Spin size="small" />}
          {sourceAvailable && keyword && matches.isError && (
            <Button type="text" onClick={() => void matches.refetch()}>
              搜索失败，重试
            </Button>
          )}
          {sourceAvailable && keyword && matches.isSuccess && !found.length && (
            <span role="status" className={styles.historyHeading}>
              未找到匹配的对话
            </span>
          )}
          {sourceAvailable &&
            conversationGroups.map(
              ({ label, items }) =>
                items.length > 0 && (
                  <div key={label} className={styles.historyGroup}>
                    <span className={styles.historyHeading}>{label}</span>
                    {items.map((conversation) => (
                      <button
                        className={styles.historyItem}
                        type="button"
                        key={conversation.id}
                        aria-current={conversationId === conversation.id ? 'page' : undefined}
                        title={conversation.title}
                        onClick={() => open(source, conversation.latestRequestId, conversation.id)}
                      >
                        {conversation.title}
                      </button>
                    ))}
                  </div>
                ),
            )}
          {sourceAvailable && keyword && matches.isSuccess && matches.hasNextPage && (
            <Button
              type="text"
              loading={matches.isFetchingNextPage}
              onClick={() => void matches.fetchNextPage()}
            >
              加载更多对话
            </Button>
          )}
        </nav>
        <div className={styles.profile}>
          <ActionMenuButton
            placement="topLeft"
            type="text"
            className={styles.accountMenu}
            label={[session.displayName, department, '用户菜单'].filter(Boolean).join('，')}
            menu={{
              items: [
                { key: 'backend', label: '后台管理', icon: <AppstoreOutlined aria-hidden /> },
                {
                  key: 'logout',
                  label: loggingOut ? '正在退出…' : '退出登录',
                  disabled: loggingOut,
                  icon: <LogoutOutlined aria-hidden />,
                },
              ],
              onClick: ({ key }) => {
                if (key === 'backend') onBack();
                if (key === 'logout') confirmDiscard('logout', onLogout);
              },
            }}
          >
            <span className={styles.avatar} aria-hidden>
              {session.displayName.slice(0, 1)}
            </span>
            <span className={styles.profileName}>
              <strong>{session.displayName}</strong>
              {department && <small>{department}</small>}
            </span>
          </ActionMenuButton>
        </div>
      </aside>
      {showNotices && (
        <FeedbackInbox
          close={() => setShowNotices(false)}
          open={(nextSource, request) => {
            setShowNotices(false);
            open(nextSource, request);
          }}
        />
      )}
      <main className={styles.main}>
        {/* 来源始终位于对话之外，在途时不会切换实际请求的来源。 */}
        <header className={styles.header}>
          <div className={styles.threadTitle}>
            <h1>问数工作台</h1>
            {title && (
              <>
                <RightOutlined aria-hidden />
                <strong title={title}>{title}</strong>
              </>
            )}
          </div>
          <div className={styles.sourcePicker}>
            <Select<string>
              ref={sourcePickerRef}
              aria-label="数据源"
              className={styles.source}
              placeholder="选择数据源"
              value={sourceAvailable ? source : undefined}
              loading={mayView && access.isPending}
              disabled={!mayView || sending || isActive}
              popupMatchSelectWidth={260}
              open={sourcePickerOpen}
              onOpenChange={setSourcePickerOpen}
              options={sourceOptions}
              onChange={(value) => {
                // 用户明确选择后才切换来源和对话上下文。
                setSourcePickerOpen(false);
                setSearch('');
                open(value);
              }}
            />
            {/* 独立的站内回告放在顶栏最右，未选数据源或失权时仍可打开。 */}
            <QueryIconButton
              className={styles.noticeTrigger}
              label="反馈回告"
              icon={<BellOutlined aria-hidden />}
              aria-haspopup="dialog"
              onClick={() => setShowNotices(true)}
            />
          </div>
        </header>
        <section
          ref={transcriptRef}
          className={styles.transcript}
          aria-label="当前问数"
          tabIndex={0}
        >
          <div className={styles.thread}>
            {/* 首次读取时在正文可用空间内提示，侧栏与输入区继续由原布局承接。 */}
            {((mayView && access.isPending) ||
              (sourceAvailable && id && readingTurn && !previewingQuestion)) && (
              <div className={styles.threadLoading} role="status">
                <div className={styles.threadLoadingIcon} aria-hidden="true">
                  <Spin size="medium" />
                </div>
                {access.isPending ? '正在读取数据源' : '正在读取对话'}
              </div>
            )}
            {!mayView && (
              <div className={styles.welcome}>
                <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="当前账号暂无问数权限。" />
              </div>
            )}
            {mayView && access.isError && (
              <div className={styles.welcomePrompt}>
                {/* 沿用工作台的数据源图标，用角标提示本次读取失败。 */}
                <span
                  className={`${styles.welcomeIcon} ${styles.sourceErrorIcon}`}
                  aria-hidden="true"
                >
                  <DatabaseOutlined />
                  <ExclamationCircleFilled className={styles.sourceErrorBadge} />
                </span>
                {/* 单独播报故障标题，按钮保留自己的键盘焦点和名称。 */}
                <div role="alert">
                  <h2>{unavailableApi ? '当前服务尚未接入问数' : '暂时无法核对数据源'}</h2>
                </div>
                <Button
                  type="primary"
                  size="large"
                  icon={<ReloadOutlined aria-hidden />}
                  onClick={() => void access.refetch()}
                >
                  重新读取
                </Button>
              </div>
            )}
            {noAccess && (
              <div className={styles.welcome}>
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description={
                    access.data?.length
                      ? '当前数据源已不可访问，请选择其他数据源。'
                      : '当前没有可用的数据源。'
                  }
                >
                  {/* 在无源原因正下方提供一个与当前身份相符的去向。 */}
                  {noSources && <EmptySourceAction session={session} />}
                </Empty>
              </div>
            )}
            {/* 首问提交时在原地淡出欢迎内容，同时显示实际送出的原问题。 */}
            {sourceAvailable && !id && (
              <div
                className={`${styles.welcomePrompt} ${styles.askWelcome}`}
                data-sending={previewingQuestion || undefined}
                aria-hidden={previewingQuestion || undefined}
              >
                <span className={styles.welcomeIcon} aria-hidden>
                  <DatabaseOutlined />
                </span>
                <h2>{canAskSource ? '想查什么数据？' : '查看历史问数'}</h2>
              </div>
            )}
            {row && turns.isError && (
              <Button
                className={styles.historyMore}
                size="small"
                onClick={() => void turns.refetch()}
              >
                重试读取同一对话的历史
              </Button>
            )}
            {/* 独立测量较早轮次，避免异步答复把当前轮次挤出视口。 */}
            {(row || previewingQuestion) && earlierTurns.length > 0 && (
              <div ref={earlierHistoryRef} className={styles.earlierHistory}>
                {!carryingHistory && previous.length > earlierTurns.length && (
                  <Button
                    className={styles.historyMore}
                    size="small"
                    onClick={() => moreHistory('before')}
                  >
                    {submittedHistory ? '查看更多问答' : '查看更早问答'}
                  </Button>
                )}
                {renderHistory(earlierTurns)}
              </div>
            )}
            {row && (
              <div ref={currentTurnRef} className={styles.currentTurn}>
                <QueryTurn
                  key={row.id}
                  row={row}
                  animateProgress={Boolean(currentSubmission)}
                  pendingStatus={
                    waiting && currentSubmission?.clarification && sending
                      ? pendingProgress
                      : undefined
                  }
                  onResultEntry={enterResult}
                  onDownload={() => void exportAnswer(row.id)}
                  onDownloadChart={() => void exportAnswer(row.id, true)}
                  onRequery={canAskSource && !waiting ? () => void send(true) : undefined}
                  onExplainAgain={mayAsk ? () => void explainAgain() : undefined}
                  onStopExplanation={mayAsk ? () => void stop() : undefined}
                />
              </div>
            )}
            {row && renderHistory(laterTurns)}
            {row && following.length > laterTurns.length && (
              <Button
                className={styles.historyMore}
                size="small"
                onClick={() => moreHistory('after')}
              >
                查看更多后续问答
              </Button>
            )}
            {/* 发送、受理后首读及真实轮次之间共用问题和进度的左右轴。 */}
            {previewingQuestion && (
              <div
                ref={pendingTurnRef}
                className={styles.turn}
                role="group"
                aria-label={currentSubmission?.question ? '正在提交的问数' : '正在读取原提交'}
              >
                {currentSubmission?.question && (
                  <p className={`${styles.question} ${styles.questionEntry}`}>
                    {currentSubmission.question}
                  </p>
                )}
                <QueryProgress animate>{pendingProgress}</QueryProgress>
              </div>
            )}
            {sourceAvailable &&
              !readingTurn &&
              (detail.isError || hiddenTurn || unverifiedTurn) && (
                <Alert
                  showIcon
                  type={hiddenTurn || inaccessible ? 'warning' : 'error'}
                  title={
                    hiddenTurn
                      ? '该轮问答已不可回看。'
                      : inaccessible
                        ? '当前权限不足，无法读取该轮问数。'
                        : '暂时无法读取该轮问数。'
                  }
                  description={
                    startFreshInConversation
                      ? '可在当前会话按当前口径提问，新问题不会继承旧条件。'
                      : undefined
                  }
                  action={
                    hiddenTurn || inaccessible ? undefined : (
                      <Button size="small" onClick={() => void detail.refetch()}>
                        重试
                      </Button>
                    )
                  }
                />
              )}
          </div>
        </section>
        <footer className={styles.footer} hidden={noSources}>
          {/* 操作提示与输入框对齐，独立于输入和历史回答。 */}
          {visibleMessage && (
            <Alert
              id={messageId}
              className={styles.composerNotice}
              type={modelConfigurationBlocked ? 'warning' : 'error'}
              showIcon
              title={visibleMessage.text}
              description={
                modelConfigurationBlocked ? '请联系管理员检查问数服务与模型配置。' : undefined
              }
              action={
                receipt && !sending ? (
                  <Button size="small" onClick={() => void checkSubmission()}>
                    核实原提交
                  </Button>
                ) : canSwitchSource && !sending && !isActive ? (
                  <Button
                    size="small"
                    onClick={() => {
                      // 展开既有来源选择器，由用户决定是否切换。
                      sourcePickerRef.current?.focus();
                      setSourcePickerOpen(true);
                    }}
                  >
                    切换数据源
                  </Button>
                ) : undefined
              }
            />
          )}
          <form
            className={styles.composer}
            onSubmit={(event) => {
              event.preventDefault();
              void send();
            }}
          >
            {/* 同一输入框承接新问题和澄清，Enter 提交，Shift+Enter 换行。 */}
            <div className={styles.composerRow}>
              <Input.TextArea
                className={styles.composerInput}
                ref={(instance) => {
                  draftRef.current = instance?.resizableTextArea?.textArea ?? null;
                }}
                aria-label={waiting ? '补充条件' : '输入问题'}
                aria-describedby={
                  [visibleMessage && messageId, draft && countId].filter(Boolean).join(' ') ||
                  undefined
                }
                value={draft}
                maxLength={QUESTION_LIMIT}
                variant="borderless"
                autoSize={{ minRows: 1, maxRows: 5 }}
                placeholder={
                  sourceAvailable && !canSubmit
                    ? '当前来源仅可回看历史'
                    : waiting
                      ? '在这里补充条件…'
                      : '输入你想查的问题…'
                }
                disabled={!canSubmit || !contextReady || sending || isActive}
                onChange={(event) => changeDraft(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
                    event.preventDefault();
                    void send();
                  }
                }}
              />
              {/* 字数随正文更新，接近上限时加重提示，空输入不占位。 */}
              {draft && (
                <span
                  id={countId}
                  className={styles.composerCount}
                  data-warning={draft.length >= QUESTION_LIMIT * 0.9}
                >
                  {draft.length} / {QUESTION_LIMIT}
                </span>
              )}
              {isActive ? (
                <Button
                  className={styles.composerAction}
                  shape="circle"
                  htmlType="button"
                  aria-label="停止问数"
                  title="停止问数"
                  icon={<StopOutlined />}
                  onClick={() => void stop()}
                  disabled={row?.cancelRequested}
                />
              ) : (
                <Button
                  className={styles.composerAction}
                  shape="circle"
                  type="primary"
                  htmlType="submit"
                  icon={<ArrowUpOutlined />}
                  aria-label="发送问题"
                  title="发送问题"
                  loading={sending}
                  disabled={!canSubmit || !contextReady || !draft.trim()}
                />
              )}
            </div>
          </form>
        </footer>
      </main>
    </div>
  );
}
