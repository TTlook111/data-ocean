import { CheckCircleOutlined } from '@ant-design/icons';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Button, Form, Grid, Input, Select, Space, Tabs } from 'antd';
import { useEffect, useRef, useState } from 'react';
import { Link, useLocation, useNavigate, useNavigationType, useSearchParams } from 'react-router';
import { inputClear, selectSearchIcon } from '../../shared/controlAccessibility';
import { api, queryString } from '../../shared/api';
import { MoreFilters } from '../../shared/MoreFilters';
import { displayTime, Status } from '../../shared/Records';
import { RecordTable } from '../../shared/RecordTable';
import type { Page } from '../../shared/contracts';
import { feedbackQueueReturnKey, type FeedbackQueueChange } from './feedbackQueueReturn';
import { originLabels, statusLabels, type Issue } from './types';
import './feedback.css';

/**
 * 结案回看包含独立结束及合并，但待办不包含等待补充。
 */
const closedStatuses = new Set(['RESOLVED', 'CLOSED_OTHER', 'MERGED']);

/**
 * 各分组只提供实际能出现的筛选状态。
 */
function statusInScope(scope: string, status: string) {
  if (scope === 'CLOSED') return closedStatuses.has(status);
  if (scope === 'MINE') return !closedStatuses.has(status) && status !== 'PENDING_SUPPLEMENT';
  return scope !== 'OWNED' || !closedStatuses.has(status);
}

/**
 * 只有本人待办可用具体动作命名入口，其他分组的下一步不代表当前人员有权执行。
 */
function detailActionLabel({ status, nextAction }: Issue, scope: string) {
  if (status === 'MERGED') return '查看合并';
  if (closedStatuses.has(status)) return '查看结果';
  if (status === 'PENDING_SUPPLEMENT' || nextAction?.startsWith('等待')) return '查看进度';
  if (scope === 'MINE' && nextAction) return nextAction;
  return nextAction ? '查看详情' : '办理';
}

/** 常用条件与收起的条件统一保存在队列地址中。 */
type Criteria = {
  /** 在事项可见信息中查询的关键词。 */
  keyword?: string;
  /** 仅查看指定业务来源。 */
  sourceId?: string;
  /** 限定事项所处阶段。 */
  status?: string;
  /** 按点踩或问数自动线索筛选。 */
  origin?: string;
  /** 用于限定当前负责人。 */
  assignee?: string;
};

/** 同次返回只对一个已确认结果强调一次。 */
type ReturnFeedback = {
  /** 返回队列的地址位置，变更筛选、页码或重新进入时不复用。 */
  locationKey: string;
  /** 状态未改变时强调事项编号。 */
  highlight?: 'status' | 'issue';
  /** 当前范围已无此事项时提示办理去向。 */
  notice?: string;
};

/**
 * 查找已受理并持久入队的待分派事项。
 */
export function FeedbackQueue() {
  // 常规桌面横滚时保留事项标识，更窄的缩放视口为中间列留出可读空间。
  const pinIssue = Grid.useBreakpoint().lg;
  const [params, setParams] = useSearchParams();
  // 标题直达证据页签，保留分组、筛选及分页，不改变当前队列地址。
  const evidenceParams = new URLSearchParams(params);
  evidenceParams.set('tab', 'evidence');
  const navigate = useNavigate();
  const location = useLocation();
  const navigationType = useNavigationType();
  const cache = useQueryClient();
  const origin = location.state as {
    /** 从详情返回后恢复焦点的行。 */
    feedbackFocus?: string;
    /** 从问题标题进入时，将键盘焦点还给标题链接。 */
    feedbackFromTitle?: boolean;
    /** 原详情入口对应的导航记录。 */
    feedbackDetailKey?: string;
  } | null;
  const focus = origin?.feedbackFocus;
  const focusPrefix = origin?.feedbackFromTitle ? 'feedback-title-' : 'feedback-issue-';
  const detailKey = origin?.feedbackDetailKey;
  // 只有同一登录会话内从详情主动返回时，才读取已确认的办理结果。
  const change =
    focus && detailKey && navigationType !== 'POP'
      ? cache.getQueryData<FeedbackQueueChange>(feedbackQueueReturnKey(detailKey))
      : undefined;
  const completed = change?.issueId === focus ? change : undefined;
  const restored = useRef<string | undefined>(undefined);
  const [returnFeedback, setReturnFeedback] = useState<ReturnFeedback>();
  const [moreOpen, setMoreOpen] = useState(false);
  const issueId = params.get('issueId') ?? '';
  const filters = {
    keyword: params.get('keyword') || undefined,
    sourceId: params.get('sourceId') || undefined,
    status: params.get('status') || undefined,
    origin: params.get('origin') || undefined,
    assignee: params.get('assignee') || undefined,
  };
  const pageNum = params.get('pageNum');
  const pageSize = params.get('pageSize');
  const scope = params.get('scope') ?? 'MINE';
  const query = queryString({ issueId, ...filters, scope, pageNum, pageSize });
  const sources = useQuery({
    queryKey: ['feedback-sources'],
    queryFn: () =>
      api<
        {
          /** 允许筛选的来源编号。 */
          id: string;
          /** 来源在反馈队列中的显示名称。 */
          name: string;
        }[]
      >('/feedback/sources'),
    retry: false,
  });
  const listing = useQuery({
    queryKey: ['feedback-issues', query],
    queryFn: () => api<Page<Issue>>('/feedback/issues?' + query),
    retry: false,
  });

  const assessingReturn = Boolean(completed && returnFeedback?.locationKey !== location.key);
  const currentPage =
    assessingReturn && listing.isSuccess && listing.isFetchedAfterMount && !listing.isFetching
      ? listing.data
      : undefined;
  const returnedIssue = currentPage?.items.find((item) => item.id === focus);
  const excludedByNumber = Boolean(issueId && issueId !== focus);
  const matchingIssue = queryString({ issueId: focus, ...filters, scope });
  const membership = useQuery({
    queryKey: ['feedback-return-membership', location.key, matchingIssue],
    // 本页没有该行时，沿用当前筛选精确查询一次，区分换页与退出当前结果。
    enabled: Boolean(currentPage && !returnedIssue && !excludedByNumber),
    queryFn: ({ signal }) => api<Page<Issue>>('/feedback/issues?' + matchingIssue, { signal }),
    refetchOnWindowFocus: false,
    retry: false,
  });
  if (completed && assessingReturn) {
    // 在首次有效结果到达时记下反馈，后续刷新不重复播放。
    if (returnedIssue) {
      setReturnFeedback({
        locationKey: location.key,
        highlight: completed.previousStatus === returnedIssue.status ? 'issue' : 'status',
      });
    } else if (currentPage && (excludedByNumber || membership.isSuccess)) {
      const absent = excludedByNumber || membership.data?.total === 0;
      const notice =
        closedStatuses.has(completed.status) && scope !== 'CLOSED'
          ? `事项 #${focus} ${statusLabels[completed.status]}，可在「结案回看」查看`
          : `事项 #${focus} 已更新，已移出当前筛选结果`;
      setReturnFeedback({ locationKey: location.key, notice: absent ? notice : undefined });
    } else if (listing.isError || membership.isError) {
      // 读取失败时交给原有错误态处理，不显示移出反馈。
      setReturnFeedback({ locationKey: location.key });
    }
  }
  const activeFeedback =
    completed && listing.isSuccess && returnFeedback?.locationKey === location.key
      ? returnFeedback
      : undefined;

  useEffect(() => {
    if (!focus || !listing.data || restored.current === location.key) return;
    if (completed && listing.isFetching) return;
    // 办理后等待列表刷新，再按原规则回到事项入口或查询框。
    restored.current = location.key;
    const trigger = document.getElementById(focusPrefix + focus);
    (trigger ?? document.getElementById('feedback-issue-filter'))?.focus({ preventScroll: true });
    if (trigger) {
      // 等待分页栏按容器宽度完成换行，再让焦点所在整行进入表头与分页之间。
      requestAnimationFrame(() => {
        // 用户已移动焦点或离开队列时，不再改变滚动位置。
        if (document.activeElement === trigger) {
          trigger.closest('tr')?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' });
        }
      });
    }
  }, [completed, focus, focusPrefix, listing.data, listing.isFetching, location.key]);

  /**
   * 详情 URL 保留当前列表条件，面包屑和返回按钮使用相同回程。
   */
  function openIssue(row: Issue) {
    navigate('/feedback/' + row.id + location.search, {
      state: {
        feedbackFromTodo: scope === 'MINE',
        feedbackTodoTask: scope === 'MINE' ? row.todoTask : undefined,
      },
    });
  }

  /**
   * 重置实际筛选条件，保留当前分组和分页大小。
   */
  function reset() {
    setMoreOpen(false);
    setParams(queryString({ pageSize, scope }));
  }

  return (
    <section className="panel records-panel feedback-records" aria-label="问题队列与处理">
      {/* 分组和查询共用工具栏，空间不足时整组换行。 */}
      <div className="feedback-queue-tools">
        {/* 分组同时影响实际查询和分页，切换后从第一页读起。 */}
        <Tabs
          className="feedback-queue-tabs"
          size="small"
          tabBarGutter={24}
          activeKey={scope}
          tabBarExtraContent={
            <div role="status">
              {/* 事项已不在当前结果时，在队列分组旁给出简短反馈。 */}
              {activeFeedback?.notice && (
                <span className="feedback-return-notice">
                  <CheckCircleOutlined aria-hidden="true" />
                  {activeFeedback.notice}
                </span>
              )}
            </div>
          }
          onChange={(value) => {
            // 切换分组时清除在目标分组不可出现的已应用状态。
            const status =
              filters.status && statusInScope(value, filters.status) ? filters.status : undefined;
            setParams(queryString({ issueId, ...filters, status, pageSize, scope: value }));
          }}
          items={[
            { key: 'MINE', label: '待我处理' },
            { key: 'OWNED', label: '我负责的' },
            { key: 'ALL', label: '全部事项' },
            { key: 'CLOSED', label: '结案回看' },
          ]}
        />
        {/* 已应用条件留在地址中，列表刷新与返回不会改变查询。 */}
        <section
          className="query-panel compact-query registry-query-panel feedback-queue-filters"
          aria-label="查询问题事项"
        >
          <Form<Criteria>
            key={queryString({ issueId, ...filters })}
            className="registry-query registry-query-three-fields"
            layout="inline"
            scrollToFirstError={{ focus: true }}
            initialValues={{ ...filters, keyword: filters.keyword || issueId || undefined }}
            onFinish={(values) => {
              // 应用查询后保留已选条件并回到第一页。
              setMoreOpen(false);
              setParams(
                queryString({
                  ...values,
                  keyword: values.keyword?.trim(),
                  assignee: values.assignee?.trim(),
                  scope,
                  pageSize,
                }),
              );
            }}
          >
            <Form.Item name="keyword">
              <Input
                id="feedback-issue-filter"
                aria-label="问题摘要或编号"
                placeholder="问题摘要或编号"
                allowClear={inputClear}
                maxLength={80}
              />
            </Form.Item>
            <Form.Item name="sourceId">
              <Select
                aria-label="数据源"
                placeholder="数据源"
                allowClear
                showSearch={{ searchIcon: selectSearchIcon, optionFilterProp: 'label' }}
                options={sources.data?.map(({ id, name }) => ({ value: id, label: name }))}
                status={sources.isError ? 'error' : undefined}
                loading={sources.isPending}
                notFoundContent={sources.isError ? '数据源加载失败' : undefined}
              />
            </Form.Item>
            <Form.Item name="status">
              <Select
                allowClear
                virtual={false}
                aria-label="事项状态"
                placeholder="全部状态"
                options={Object.entries(statusLabels)
                  .filter(([value]) => statusInScope(scope, value))
                  .map(([value, label]) => ({ value, label }))}
              />
            </Form.Item>
            {/* 低频条件按用户应用的组数标记，收起后仍与队列查询一致。 */}
            <div className="registry-query-actions">
              <Space>
                <MoreFilters
                  open={moreOpen}
                  setOpen={setMoreOpen}
                  count={Number(Boolean(filters.origin)) + Number(Boolean(filters.assignee))}
                >
                  <Form.Item name="origin">
                    <Select
                      allowClear
                      virtual={false}
                      aria-label="事项来源"
                      placeholder="全部来源"
                      options={Object.entries(originLabels).map(([value, label]) => ({
                        value,
                        label,
                      }))}
                    />
                  </Form.Item>
                  <Form.Item name="assignee">
                    <Input
                      allowClear={inputClear}
                      maxLength={80}
                      aria-label="负责人姓名"
                      placeholder="负责人姓名"
                    />
                  </Form.Item>
                </MoreFilters>
                <Button htmlType="submit">查询</Button>
                <Button onClick={reset}>重置</Button>
              </Space>
            </div>
          </Form>
        </section>
      </div>
      {/* 台账已关联的事项才在后台出现，查询失败交给共用状态处理。 */}
      <RecordTable<Issue>
        rowKey="id"
        dataSource={listing.data?.items}
        loading={listing.isPending}
        error={listing.error}
        retry={listing.refetch}
        filtered={Boolean(issueId || Object.values(filters).some(Boolean))}
        onReset={reset}
        emptyDescription={scope === 'MINE' ? '暂无待办事项' : '暂无入队事项'}
        // 状态和操作按完整文字定宽，其余各列按预算分配余宽。
        flexibleColumns={[0, 1, 3, 4]}
        columns={[
          {
            title: '问题 / 编号',
            key: 'issue',
            width: 248,
            fixed: pinIssue ? 'left' : undefined,
            render: (_, row) => (
              // 问题和编号共用一个键盘入口，与右侧办理动作分开。
              <Link
                id={'feedback-title-' + row.id}
                className="feedback-table-value"
                to={`/feedback/${row.id}?${evidenceParams}`}
                state={{ feedbackFromTitle: true }}
              >
                <span className="feedback-table-primary" title={row.summary}>
                  {row.summary || '查看原问题与证据'}
                </span>
                <small
                  title={
                    row.referenceCount
                      ? `#${row.id} · ${row.referenceCount} 个关联问数`
                      : `#${row.id}`
                  }
                >
                  <span
                    className={
                      activeFeedback?.highlight === 'issue' && row.id === focus
                        ? 'feedback-return-highlight'
                        : undefined
                    }
                  >
                    #{row.id}
                  </span>
                  {row.referenceCount ? ` · ${row.referenceCount} 个关联问数` : ''}
                </small>
              </Link>
            ),
          },
          {
            title: '数据源 / 来源',
            key: 'source',
            width: 232,
            render: (_, row) => (
              // 主行显示数据源，次行区分点踩、知识缺口和技术失败。
              <div className="feedback-table-value">
                <span className="feedback-table-primary" title={row.sourceName}>
                  {row.sourceName}
                </span>
                <small>{originLabels[row.origin] ?? row.origin}</small>
              </div>
            ),
          },
          {
            title: '状态',
            dataIndex: 'status',
            width: 112,
            render: (state: string, row) => (
              <span
                className={
                  activeFeedback?.highlight === 'status' && row.id === focus
                    ? 'feedback-return-highlight'
                    : undefined
                }
              >
                <Status value={state} label={statusLabels[state]} />
              </span>
            ),
          },
          {
            title: '负责人',
            dataIndex: 'assigneeName',
            width: 116,
            ellipsis: true,
            render: (value: string | null) => value ?? '待分派',
          },
          {
            title: '时间',
            key: 'time',
            width: 214,
            render: (_, row) => (
              <div className="feedback-table-value feedback-date-cell">
                {/* 最近更新用于快速定位近期事项，提出时间仍按上海业务时区展示。 */}
                <span>更新 {displayTime(row.updatedAt)}</span>
                <small>提出 {displayTime(row.createdAt)}</small>
              </div>
            ),
          },
          {
            title: '下一步',
            key: 'action',
            width: 156,
            fixed: 'right',
            className: 'record-actions-cell',
            render: (_, row) => {
              // 保留事项编号与行焦点标识，办理资格由详情核验。
              const actionLabel = detailActionLabel(row, scope);
              return (
                <div className="feedback-queue-action">
                  <Button
                    id={'feedback-issue-' + row.id}
                    type="link"
                    aria-label={`${actionLabel}，事项 #${row.id}`}
                    onClick={() => openIssue(row)}
                  >
                    {actionLabel}
                  </Button>
                  {/* 回看入口和实际下一步不同才补充说明，办理始终由详情核权。 */}
                  {row.nextAction && row.nextAction !== actionLabel && (
                    <small>{row.nextAction}</small>
                  )}
                </div>
              );
            },
          },
        ]}
        pagination={{
          current: listing.data?.pageNum ?? 1,
          pageSize: listing.data?.pageSize ?? 10,
          total: listing.data?.total,
          onChange: (nextPage, size) => {
            // 切页只改变分页，不覆盖已应用的过滤条件。
            setParams(
              queryString({
                issueId,
                ...filters,
                scope,
                pageNum: nextPage,
                pageSize: size,
              }),
            );
          },
        }}
      />
    </section>
  );
}
