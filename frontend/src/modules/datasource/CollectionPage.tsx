import { DetailDialog } from '../../shared/DetailDialog';
import {
  Alert,
  Button,
  Descriptions,
  Empty,
  Form,
  Input,
  Modal,
  Progress,
  Select,
  Space,
} from 'antd';
import {
  CheckOutlined,
  DatabaseOutlined,
  PlayCircleOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router';
import { inputClear, selectSearchIcon, useAppFeedback } from '../../shared/controlAccessibility';
import { api, queryString } from '../../shared/api';
import { pollingRead } from '../../shared/polling';
import { CellTooltip } from '../../shared/CellTooltip';
import { LoadingStatus } from '../../shared/LoadingIndicator';
import { displayTime, readErrorMessage, ReadState } from '../../shared/Records';
import { RecordTable } from '../../shared/RecordTable';
import { MoreFilters } from '../../shared/MoreFilters';
import { QueryDateRange } from '../../shared/QueryDateRange';
import { ReviewDialog } from '../../shared/ReviewDialog';
import type { ReviewSubmission } from '../../shared/ReviewDialog';
import { allowed, useSession } from '../../shared/session';
import type { Page, Preview } from '../../shared/contracts';
import { DatasourceStatus, datasourceLabel, datasourceOptions } from './Presentation';
import type { CollectionTask, SourceOption } from './types';

/**
 * 后台单源页面共用来源选择，只有首次进入未指定来源的列表才使用默认项。
 */
export function useSourceSelection(
  purpose:
    | 'CATALOG'
    | 'COLLECTIONS'
    | 'BUSINESS_NOTES'
    | 'GOVERNANCE'
    | 'KNOWLEDGE'
    | 'TEST_CASES'
    | 'KNOWLEDGE_RELEASES',
  mode: 'list' | 'detail' = 'list',
) {
  const [params, setParams] = useSearchParams();
  // 资料和题单的编辑器与列表共用路由，进入办理时也必须带有原来源。
  const fixedSource =
    mode === 'detail' ||
    (purpose === 'BUSINESS_NOTES' && params.has('edit')) ||
    (purpose === 'TEST_CASES' && params.has('testId'));
  const sources = useQuery({
    queryKey: ['datasource-options', purpose],
    queryFn: () => api<SourceOption[]>('/datasources/options?purpose=' + purpose),
    // 编辑期间不因窗口切回、断网恢复时的选项读取失败卸载草稿，提交仍由服务端核验。
    refetchOnWindowFocus: !fixedSource,
    refetchOnReconnect: !fixedSource,
  });
  const [initialId, setInitialId] = useState<string>();
  const requested = params.getAll('source');
  const sourceId = fixedSource ? requested[0] : (requested[0] ?? initialId);
  const options = sources.isSuccess ? sources.data : [];
  let selected: SourceOption | undefined;
  if (sourceId === undefined && !fixedSource) {
    // 目录与采集按原顺序展示，其他工作台优先选择已启用的源。
    const preferEnabled = purpose !== 'CATALOG' && purpose !== 'COLLECTIONS';
    selected =
      (preferEnabled ? options.find((item) => item.lifecycle === 'ENABLED') : undefined) ??
      options[0];
    // 只记住首次展示的编号，选项刷新、重排或撤权都不能改变操作对象。
    if (selected) setInitialId(selected.id);
  } else if (sourceId && requested.length <= 1) {
    // 显式空值、重复参数和不在当前可选范围内的编号都不能回退到其他源。
    selected = options.find((item) => item.id === sourceId);
  }
  // 未命中的编号不能流入列表或写操作，提示区只需知道是否已有指定来源。
  const unavailable = { requested: sourceId !== undefined || fixedSource, sources: options };
  return { params, setParams, sources, selected, unavailable };
}

/**
 * 选择器只显示实际命中的来源，失效时清空之前显示的名称。
 */
export function SourcePicker({
  sources,
  selected,
  choose,
  withLabel = false,
}: {
  /** 当前页面可选的数据源。 */
  sources?: SourceOption[];
  /** 当前列表对应的来源。 */
  selected?: SourceOption;
  /** 用户明确选择后切换页面来源。 */
  choose: (id: string) => void;
  /** 有独立来源栏的页面沿用原型的明示来源标签。 */
  withLabel?: boolean;
}) {
  const picker = (
    <Select
      className="ds-source-picker"
      showSearch={{ searchIcon: selectSearchIcon }}
      optionFilterProp="label"
      placeholder="选择数据源"
      prefix={<DatabaseOutlined aria-hidden="true" />}
      aria-label="当前数据源"
      disabled={!sources?.length}
      value={selected?.id ?? null}
      options={sources?.map((source) => ({ value: source.id, label: source.name })) ?? []}
      onChange={choose}
    />
  );
  return withLabel ? (
    <div className="ds-source-context">
      <span>当前数据源</span>
      {picker}
    </div>
  ) : (
    picker
  );
}

/**
 * 区分指定来源失效与尚无数据源，不披露源是否存在或具体授权情况。
 */
export function SourceUnavailable({
  requested,
  sources,
  choose,
}: {
  /** 地址或首次展示是否已确定过操作对象。 */
  requested: boolean;
  /** 当前可供重新选择的来源。 */
  sources: SourceOption[];
  /** 缺少常驻来源栏时，提供回到新源列表的入口。 */
  choose?: (id: string) => void;
}) {
  const session = useSession();
  const navigate = useNavigate();
  const manage = !sources.length && allowed(session, 'sources.view') && (
    <Button onClick={() => navigate('/datasources')}>前往数据源管理</Button>
  );
  return (
    <div className="panel ds-source-empty" role="status">
      {/* 失效时明确阻断，页面没有常驻来源栏才在此提供选择器。 */}
      {requested ? (
        <div className="read-failure">
          <span className="read-state-icon" aria-hidden="true">
            <DatabaseOutlined />
          </span>
          <div className="read-failure-copy">
            <h3>所选数据源不可用</h3>
            {!sources.length ? <p>暂无其他可选数据源</p> : !choose && <p>请重新选择数据源</p>}
          </div>
          {choose && sources.length > 0 && <SourcePicker sources={sources} choose={choose} />}
          {manage}
        </div>
      ) : (
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无可选数据源">
          {manage}
        </Empty>
      )}
    </div>
  );
}

/**
 * 采集和重试沿用一次真实采集范围与账号核对。
 */
export async function prepareCollection(
  source: SourceOption,
  done: (taskId: string) => void,
  retryOfTaskId?: string,
): Promise<ReviewSubmission> {
  const path = '/datasources/' + source.id;
  const proposal = { retryOfTaskId };
  const expectedVersion = source.version;
  const preview = await api<Preview>(path + '/impact-preview', {
    method: 'POST',
    body: { action: 'START_COLLECTION', expectedVersion, proposal },
  });
  return {
    title: retryOfTaskId ? '重新采集' : '发起采集',
    preview,
    path: path + '/collections',
    method: 'POST',
    operation: retryOfTaskId ? 'collections.retry' : 'collections.collect',
    body: { expectedVersion, retryOfTaskId },
    confirmText: '开始采集',
    successText: '采集任务已发起',
    done,
  };
}

/**
 * 任务记录显示服务器真实状态、完整进度与回看的后续操作。
 */
export function CollectionPage() {
  const session = useSession();
  const cache = useQueryClient();
  const { message } = useAppFeedback();
  const navigate = useNavigate();
  const { params, setParams, sources, selected, unavailable } = useSourceSelection('COLLECTIONS');
  const [form] = Form.useForm();
  const [moreOpen, setMoreOpen] = useState(false);
  // 表内打开与外部直达共用任务地址，浏览器后退也能重新打开同一条记录。
  const opened = params.get('task');
  const initialTask = useRef(opened);
  const [review, setReview] = useState<ReviewSubmission | null>(null);
  const [cancelling, setCancelling] = useState<CollectionTask | null>(null);
  const [reason, setReason] = useState('');
  // 版本与影响须按同一个原因串行核对，失败不清空输入。
  const [checkingCancel, setCheckingCancel] = useState(false);
  const [cancelError, setCancelError] = useState<string>();
  const page = Number(params.get('pageNum') ?? 1);
  const size = Number(params.get('pageSize') ?? 10);
  // 详情编号不参与列表查询，开关弹窗不改变结果或重新请求列表。
  const filters = { ...Object.fromEntries(params), source: selected?.id, task: undefined };
  const listSearch = queryString(filters);
  const collectionSearch = '?' + queryString({ ...filters, task: opened });
  const list = useQuery({
    queryKey: ['collection-list', selected?.id, listSearch],
    queryFn: pollingRead<Page<CollectionTask>>(
      '/datasources/' + selected?.id + '/collections?' + listSearch,
    ),
    enabled: Boolean(selected),
    refetchInterval: (query) =>
      query.state.data?.items.some((task) => ['QUEUED', 'RUNNING'].includes(task.state))
        ? 1200
        : false,
  });
  const sourceId = selected?.id;
  const detail = useQuery({
    queryKey: ['collection', opened, sourceId],
    queryFn: pollingRead<CollectionTask>('/collection-tasks/' + opened),
    enabled: Boolean(selected && opened),
    refetchInterval: (query) =>
      query.state.data?.sourceId === sourceId &&
      ['QUEUED', 'RUNNING'].includes(query.state.data?.state ?? '')
        ? 1000
        : false,
  });
  // 任务按全局编号读取。来源不一致时不展示详情，不订阅进度，也不开放跨源操作。
  const mismatched = detail.data && detail.data.sourceId !== sourceId;
  const task = detail.error || mismatched ? undefined : detail.data;
  const active = ['QUEUED', 'RUNNING'].includes(task?.state ?? '');
  const taskNoKeyword = params.get('taskNoKeyword') ?? '';
  const triggerKind = params.get('triggerKind') ?? undefined;
  const taskState = params.get('state') ?? undefined;
  const from = params.get('fromDate');
  const to = params.get('toDate');
  const hasFilters = ['taskNoKeyword', 'triggerKind', 'fromDate', 'toDate', 'state'].some((key) =>
    params.has(key),
  );

  useEffect(() => {
    // 来源或已应用条件变化时恢复表单，不因任务推送、翻页或关闭详情丢弃输入。
    if (!sourceId) return;
    form.setFieldsValue({
      taskNoKeyword,
      triggerKind,
      state: taskState,
      dates: from || to ? [from ? dayjs(from) : null, to ? dayjs(to) : null] : undefined,
    });
  }, [form, sourceId, taskNoKeyword, triggerKind, taskState, from, to]);

  useEffect(() => {
    // 从目录返回时原按钮已经卸载，首次关闭详情后定位原行。表内打开仍由弹窗恢复焦点。
    if (opened || !initialTask.current || !list.isSuccess) return;
    document.getElementById('collection-task-' + initialTask.current)?.focus();
    initialTask.current = null;
  }, [opened, list.isSuccess]);

  /**
   * 固定实际来源与已提交的查询条件，开关弹窗只替换当前历史记录。
   */
  function showTask(taskId?: string) {
    setParams(queryString({ ...filters, task: taskId }), { replace: true });
  }

  /**
   * 清空任务筛选时保留当前源和每页条数。
   */
  function reset() {
    setMoreOpen(false);
    form.setFieldsValue({
      taskNoKeyword: undefined,
      triggerKind: undefined,
      dates: undefined,
      state: undefined,
    });
    setParams({ source: selected?.id ?? '', pageSize: String(size) });
    form.focusField('taskNoKeyword');
  }

  useEffect(() => {
    // 订阅真实任务版本，事件只触发读取，同步失败时仍由查询回读原任务。
    if (!opened || !active) return;
    const stream = new EventSource('/api/v1/collection-tasks/' + opened + '/events');
    /**
     * 任务事件到达后同时刷新详情与列表，统一以服务端的最新状态为准。
     */
    const updated = () => {
      void cache.invalidateQueries({ queryKey: ['collection', opened] });
      void cache.invalidateQueries({ queryKey: ['collection-list'] });
    };
    for (const name of [
      'collection.snapshot',
      'collection.progress',
      'task.cancellation',
      'collection.finished',
    ]) {
      // 只响应当前任务允许的状态事件。
      stream.addEventListener(name, updated);
    }
    stream.onerror = () => stream.close();
    return () => stream.close();
  }, [active, opened, cache]);

  /**
   * 从当前来源和原任务继续办理，操作成功后回读实际结果。
   */
  async function start(parent?: string) {
    if (!selected) return;
    try {
      setReview(
        await prepareCollection(
          selected,
          (taskId) => {
            setReview(null);
            // 发起或重试后按新任务回执定位。
            showTask(taskId);
            void list.refetch();
          },
          parent,
        ),
      );
    } catch (error) {
      message.error((error as Error).message);
    }
  }

  /**
   * 取消使用实际任务版本，读进度后再说明后果。
   */
  async function cancel() {
    if (!cancelling || checkingCancel) return;
    setCheckingCancel(true);
    setCancelError(undefined);
    try {
      // 重试也从原任务读取当前版本，不沿用上一次的预览。
      const path = '/collection-tasks/' + cancelling.taskId;
      // 订阅刷新失败后，手动重读也要恢复当前详情，返回修改时以同一个任务状态判断。
      const { data: latest } = await detail.refetch({ throwOnError: true });
      if (
        !latest ||
        latest.taskId !== cancelling.taskId ||
        latest.sourceId !== cancelling.sourceId ||
        latest.stopProgress ||
        !['QUEUED', 'RUNNING'].includes(latest.state)
      ) {
        // 任务已结束、已受理取消或上下文已变化，不再发送旧的影响预览。
        setCancelling(null);
        void message.warning('任务状态已变化，请重新查看');
        return;
      }
      const expectedVersion = latest.version;
      const preview = await api<Preview>(path + '/impact-preview', {
        method: 'POST',
        body: { action: 'CANCEL_COLLECTION', expectedVersion, proposal: { reason } },
      });
      setCancelling(null);
      setReview({
        title: '核对取消采集',
        preview,
        path: path + '/cancel',
        method: 'POST',
        operation: 'collections.cancel',
        body: { reason, expectedVersion },
        danger: true,
        confirmText: '确认取消采集',
        done: () => {
          // 服务端接收取消后再回读任务，不能在预览时改写运行状态。
          setReview(null);
          void list.refetch();
          void detail.refetch();
        },
      });
    } catch (error) {
      // 读任务与读影响共用弹窗内的恢复入口。
      setCancelError(error instanceof Error ? readErrorMessage(error) : '无法核对取消影响，请重试');
    } finally {
      // 失败时允许修改原因和重新核对。
      setCheckingCancel(false);
    }
  }

  return (
    <section className="record-page" aria-label="采集记录">
      {/* 来源、记录查询及主要操作沿用同一工作区。 */}
      <div className="panel ds-toolbar">
        <SourcePicker
          withLabel
          sources={sources.data}
          selected={selected}
          choose={(source) => setParams({ source })}
        />
        {selected?.lifecycle === 'ENABLED' && allowed(session, 'collections.collect') && (
          <Button
            type="primary"
            icon={<PlayCircleOutlined aria-hidden />}
            onClick={() => void start()}
          >
            发起采集
          </Button>
        )}
      </div>
      <ReadState
        error={sources.error}
        loading={sources.isPending}
        retry={() => void sources.refetch()}
      >
        {selected ? (
          <>
            {/* 仅在存在可用来源时显示该源的记录筛选。 */}
            <div className="panel query-panel ds-query-panel compact-query">
              <Form
                name="collection-query"
                layout="inline"
                form={form}
                onFinish={() => {
                  // 保留未展开的日期条件，只有查询或重置才应用。
                  const values = form.getFieldsValue(true);
                  setMoreOpen(false);
                  // 将实际开始日区间放入查询参数，切页时保留已确认条件。
                  const range = values.dates;
                  setParams(
                    new URLSearchParams(
                      queryString({
                        source: selected?.id,
                        taskNoKeyword: values.taskNoKeyword,
                        triggerKind: values.triggerKind,
                        fromDate: range?.[0]?.format('YYYY-MM-DD'),
                        toDate: range?.[1]?.format('YYYY-MM-DD'),
                        state: values.state,
                        pageSize: size,
                      }).replace(/^\?/, ''),
                    ),
                  );
                  form.focusField('taskNoKeyword');
                }}
              >
                <Form.Item name="taskNoKeyword">
                  <Input
                    aria-label="采集编号"
                    placeholder="采集编号"
                    prefix={<SearchOutlined aria-hidden />}
                    allowClear={inputClear}
                  />
                </Form.Item>
                <Form.Item name="triggerKind">
                  <Select
                    aria-label="发起方式"
                    placeholder="发起方式"
                    allowClear
                    options={datasourceOptions(['MANUAL', 'RETRY', 'SCHEDULED'])}
                  />
                </Form.Item>
                {/* 日期收入更多筛选，常用的采集条件和操作保持一行。 */}
                <Form.Item name="state" className="status-query">
                  <Select
                    aria-label="任务状态"
                    placeholder="任务状态"
                    allowClear
                    options={datasourceOptions([
                      'QUEUED',
                      'RUNNING',
                      'SUCCEEDED',
                      'FAILED',
                      'CANCELLED',
                    ])}
                  />
                </Form.Item>
                <div className="query-tail-actions">
                  <Space>
                    <MoreFilters
                      open={moreOpen}
                      setOpen={setMoreOpen}
                      count={Number(Boolean(from || to))}
                    >
                      <Form.Item name="dates" className="query-more-date">
                        <QueryDateRange label="采集开始时间范围" />
                      </Form.Item>
                    </MoreFilters>
                    <Button htmlType="submit">查询</Button>
                    <Button onClick={reset}>重置</Button>
                  </Space>
                </div>
              </Form>
            </div>
            {/* 任务结果与分页沿用后台共用表格。 */}
            <section className="panel records-panel" aria-label="采集任务列表">
              <RecordTable<CollectionTask>
                rowKey="taskId"
                dataSource={list.data?.items}
                loading={list.isPending}
                error={list.error}
                retry={() => void list.refetch()}
                filtered={hasFilters}
                onReset={reset}
                emptyDescription="该数据源暂无采集记录"
                pagination={{
                  current: list.data?.pageNum ?? page,
                  pageSize: size,
                  total: list.data?.total ?? 0,
                  onChange: (pageNum, pageSize) =>
                    setParams({
                      ...Object.fromEntries(params),
                      source: selected?.id ?? '',
                      pageNum: String(pageNum),
                      pageSize: String(pageSize),
                    }),
                }}
                columns={[
                  {
                    title: '采集编号',
                    width: 188,
                    render: (_, item) => (
                      <CellTooltip text={item.taskNo}>
                        {/* 编号仍是原任务的详情入口，关闭后焦点回到同一个按钮。 */}
                        <Button
                          type="link"
                          id={'collection-task-' + item.taskId}
                          className="cell-title ds-task-number"
                          onClick={() => showTask(item.taskId)}
                        >
                          {item.taskNo}
                        </Button>
                      </CellTooltip>
                    ),
                  },
                  {
                    title: '发起方式',
                    width: 110,
                    render: (_, item) => (
                      <>
                        {datasourceLabel(item.triggerKind)}
                        <small className="ds-secondary">{item.actor.name}</small>
                      </>
                    ),
                  },
                  {
                    title: '采集范围',
                    width: 190,
                    render: (_, item) => (
                      <span className="cell-text" title={item.scopeLabel}>
                        {item.scopeLabel}
                      </span>
                    ),
                  },
                  {
                    title: '开始时间',
                    width: 145,
                    render: (_, item) => displayTime(item.startedAt),
                  },
                  {
                    title: '任务状态',
                    width: 100,
                    render: (_, item) => <DatasourceStatus value={item.state} />,
                  },
                  {
                    title: '采集结果',
                    width: 190,
                    render: (_, item) =>
                      item.content?.failureMessage ??
                      item.stopProgress?.message ??
                      (item.state === 'SUCCEEDED'
                        ? item.content?.collectedObjectCount + ' 个对象'
                        : '—'),
                  },
                  {
                    title: '操作',
                    width: 130,
                    fixed: 'right',
                    className: 'record-actions-cell',
                    render: (_, item) => (
                      <Button type="link" onClick={() => showTask(item.taskId)}>
                        详情
                      </Button>
                    ),
                  },
                ]}
              />
            </section>
          </>
        ) : (
          <SourceUnavailable {...unavailable} />
        )}
      </ReadState>
      {/* 任务详情只显示本状态实际拥有的证据和操作。 */}
      {selected && opened && (
        <DetailDialog
          title={task?.taskNo ?? '采集任务'}
          close={() => showTask()}
          actions={
            task && (
              <Space wrap>
                {/* 仅有变化时进入该次采集的变化结果，保留原列表查询与任务。 */}
                {task.state === 'SUCCEEDED' && (task.content?.changeCount ?? 0) > 0 && (
                  <Button
                    onClick={() => {
                      // 只有结构变化按任务限定范围，目录与独立变化页共用返回地址。
                      const catalog = allowed(session, 'catalog.view');
                      navigate(
                        (catalog ? '/catalog?' : '/collections/changes?') +
                          queryString({
                            source: task.sourceId,
                            tab: catalog ? 'changes' : undefined,
                            taskId: task.taskId,
                          }),
                        { state: { collectionSearch } },
                      );
                    }}
                  >
                    查看结构变化（{task.content?.changeCount}）
                  </Button>
                )}
                {/* 目录始终读取同源最新结果，任务快照仅供页面对照。 */}
                {task.state === 'SUCCEEDED' && allowed(session, 'catalog.view') && (
                  <Button
                    type="primary"
                    onClick={() =>
                      navigate('/catalog?' + queryString({ source: task.sourceId }), {
                        state: {
                          catalogTask: {
                            search: collectionSearch,
                            snapshotId: task.content?.snapshotId,
                          },
                        },
                      })
                    }
                  >
                    查看当前目录
                  </Button>
                )}
                {['FAILED', 'CANCELLED'].includes(task.state) &&
                  allowed(session, 'collections.retry') && (
                    <Button type="primary" onClick={() => void start(task.taskId)}>
                      重新采集
                    </Button>
                  )}
                {['QUEUED', 'RUNNING'].includes(task.state) &&
                  !task.stopProgress &&
                  allowed(session, 'collections.cancel') && (
                    <Button
                      danger
                      onClick={() => {
                        // 取消核对基于当前详情任务，更新时拉取最新版本。
                        setCancelling(task);
                        setCancelError(undefined);
                        setReason('');
                      }}
                    >
                      取消采集
                    </Button>
                  )}
              </Space>
            )
          }
        >
          <ReadState
            error={detail.error}
            loading={detail.isPending}
            retry={() => void detail.refetch()}
          >
            {mismatched && <Alert type="warning" showIcon title="该采集任务不属于当前数据源" />}
            {task && <TaskInformation task={task} />}
          </ReadState>
        </DetailDialog>
      )}
      {/* 两次读取都成功后才能进入危险操作确认。 */}
      {cancelling && (
        <Modal
          centered
          open
          title="取消采集"
          onCancel={checkingCancel ? undefined : () => setCancelling(null)}
          closable={!checkingCancel}
          cancelButtonProps={{ disabled: checkingCancel }}
          confirmLoading={checkingCancel}
          okText="核对"
          okButtonProps={{ disabled: !reason.trim() }}
          onOk={() => void cancel()}
        >
          {cancelError && (
            <Alert type="error" showIcon title={cancelError} className="form-alert" />
          )}
          <Input.TextArea
            disabled={checkingCancel}
            aria-label="取消原因"
            placeholder="填写取消原因"
            value={reason}
            maxLength={500}
            onChange={(event) => setReason(event.target.value)}
          />
        </Modal>
      )}
      {review && (
        <ReviewDialog
          submission={review}
          close={() => {
            // 取消核对返回原输入，保留已填原因。终态、换源和失权时不再开放取消操作。
            setReview(null);
            if (
              task &&
              active &&
              !task.stopProgress &&
              review.operation === 'collections.cancel' &&
              review.path === '/collection-tasks/' + task.taskId + '/cancel' &&
              allowed(session, 'collections.cancel')
            ) {
              setCancelling(task);
            }
          }}
        />
      )}
    </section>
  );
}

/**
 * 保留成功、失败、排队、读取和等待停止之间的事实差异。
 */
function TaskInformation({
  task,
}: {
  /** 要展示执行阶段和结果的采集任务。 */
  task: CollectionTask;
}) {
  const content = task.content;
  const counts = content?.counts;
  return (
    <>
      <Descriptions
        className="ds-detail-facts ds-task-facts"
        colon={false}
        column={2}
        size="small"
        items={[
          { key: 'state', label: '任务状态', children: <DatasourceStatus value={task.state} /> },
          {
            key: 'trigger',
            label: '发起方式',
            children: datasourceLabel(task.triggerKind) + ' · ' + task.actor.name,
          },
          { key: 'scope', label: '采集范围', children: task.scopeLabel, span: 2 },
          { key: 'account', label: '采集账号', children: task.account },
          { key: 'revision', label: '配置修订', children: task.configRevision },
          { key: 'start', label: '开始时间', children: displayTime(task.startedAt) },
          { key: 'end', label: '结束时间', children: displayTime(task.endedAt) },
        ]}
      />
      {/* 仅完整枚举后显示可靠总数和进度比例。 */}
      {task.state === 'RUNNING' && (
        <section className="ds-detail-block">
          <h3>当前进度</h3>
          <p>
            {counts?.totalCount ? (
              (task.stopProgress?.message ?? datasourceLabel(content?.phase))
            ) : (
              <LoadingStatus>
                {task.stopProgress?.message ??
                  (content?.phase ? datasourceLabel(content.phase) : '采集中')}
              </LoadingStatus>
            )}
          </p>
          {counts && (
            <p>
              已发现 {counts.discoveredCount} 个，已尝试读取 {counts.attemptedCount} 个
            </p>
          )}
          {!!counts?.totalCount && (
            <Progress percent={Math.floor((100 * counts.attemptedCount) / counts.totalCount)} />
          )}
        </section>
      )}
      {task.state === 'SUCCEEDED' && (
        <section className="ds-detail-block ds-task-result" aria-label="采集结果">
          <span className="ds-identity-icon" aria-hidden="true">
            <CheckOutlined />
          </span>
          <div>
            <h3 className="ds-section-heading">{datasourceLabel(content?.analysis)}</h3>
            <p>
              {content?.collectedObjectCount} 个对象 · 快照 {content?.snapshotId}
            </p>
          </div>
        </section>
      )}
      {content?.failureMessage && (
        <section className="ds-detail-block">
          <h3>失败原因</h3>
          <p>{content.failureMessage}</p>
        </section>
      )}
      {content?.reason && (
        <section className="ds-detail-block">
          <h3>取消原因</h3>
          <p>{content.reason}</p>
        </section>
      )}
    </>
  );
}
