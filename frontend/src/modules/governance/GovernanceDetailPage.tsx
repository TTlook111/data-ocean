import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Empty,
  Input,
  Segmented,
  Space,
  Tabs,
  Tag,
} from 'antd';
import { SearchOutlined } from '@ant-design/icons';
import { useQuery } from '@tanstack/react-query';
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type ComponentRef,
} from 'react';
import {
  useLocation,
  useNavigate,
  useNavigationType,
  useParams,
  useSearchParams,
} from 'react-router';
import { workspaceParent } from '../../app/workspaceParent';
import { inputClear, useAppFeedback } from '../../shared/controlAccessibility';
import { api, queryString } from '../../shared/api';
import { displayTime, readErrorMessage, ReadState } from '../../shared/Records';
import { useReturnFocus } from '../../shared/useReturnFocus';
import { allowed, useSession } from '../../shared/session';
import type { Page } from '../../shared/contracts';
import { GovernanceBatch, type BatchRun } from './GovernanceBatch';
import { GovernanceEditor } from './GovernanceEditor';
import { playGovernanceCue } from './governanceMotion';
import { GovernanceDiscoveryPanel, type DiscoveryKind } from './GovernanceDiscoveryPanel';
import { GovernanceStatus } from './GovernanceStatus';
import { definitionLabel, definitionValue } from './definitionValue';
import {
  sameGovernanceTarget,
  type ColumnRow,
  type GenerationTarget,
  type GovernanceObject,
  type History,
  type Item,
  type Target,
} from './types';
import './governance.css';

/**
 * 按稳定来源和字段进入同一表的治理详情。
 */
export function GovernanceDetailPage() {
  const { id } = useParams();
  const [params, setParams] = useSearchParams();
  const location = useLocation();
  const { message } = useAppFeedback();
  const firstColumn = useRef<AbortController>(undefined);
  useEffect(() => {
    // 返回、换表或离开详情后，原字段定位不再控制当前页签。
    return () => firstColumn.current?.abort();
  }, [location.key]);
  const { governanceReviewPath, ...state } = (location.state ?? {}) as {
    /** 从复核入口进入时保存的返回地址。 */
    governanceReviewPath?: string;
    [key: string]: unknown;
  };
  const navigate = useNavigate();
  const navigationType = useNavigationType();
  const session = useSession();
  const parent = workspaceParent('/governance/:id', location, session.permissionCodes);
  const source = params.get('source');
  const base = '/governance/sources/' + source + '/objects/' + id;
  const object = useQuery({
    queryKey: ['governance', source, 'object', id],
    queryFn: () => api<GovernanceObject>(base),
    enabled: Boolean(source && id),
  });
  const pendingTarget = object.data?.nextPendingTarget;
  const [opening, setOpening] = useState<{
    /** 初次定位所属的数据源和表。 */
    base: string;
    /** 入口没有指定条目时首次打开的字段或表说明。 */
    entry: string;
  }>();
  if (object.data && opening?.base !== base) {
    // 只有首次进入按待办定位，确认后刷新待办不能替用户切换编辑对象。
    setOpening({
      base,
      entry: pendingTarget?.kind === 'COLUMN' ? pendingTarget.targetId : 'table',
    });
  }
  // 明确选择表说明时不能被当前待办字段抢占，否则会在表说明页编辑字段。
  const choice =
    params.get('section') === 'table'
      ? 'table'
      : (params.get('entry') ?? opening?.entry ?? 'table');
  const tab = params.get('section') ?? (choice === 'table' ? 'table' : 'columns');
  const discoveryKind = tab === 'relations' ? 'RELATION' : tab === 'metrics' ? 'METRIC' : undefined;
  const key = choice === 'table' ? 'TABLE/' + id : 'COLUMN/' + choice;
  const itemPath = base + '/items/' + key;
  const item = useQuery({
    queryKey: ['governance', source, 'item', id, key],
    queryFn: () => api<Item>(itemPath),
    enabled: Boolean(object.data) && !discoveryKind,
  });
  const [fieldQuery, setFieldQuery] = useState<{
    /** 字段名或原注释的搜索词。 */
    keyword: string;
    /** 导航中选中的治理状态。 */
    status: string;
    /** 普通翻页的目标页，确认后作为查找起点。 */
    pageNum: number;
    /** 从待处理切回全部时需要保留的字段编号。 */
    locateId?: string;
  }>({ keyword: '', status: 'ALL', pageNum: 1 });
  const { keyword: fieldTerm, status: fieldState } = fieldQuery;
  const fieldSearch = useRef<ComponentRef<typeof Input>>(null);
  const fieldList = useRef<HTMLDivElement>(null);
  const editorContent = useRef<HTMLDivElement>(null);
  const checkedReview = useRef<string | undefined>(undefined);
  const handledReview = useRef<string | undefined>(undefined);
  const [batchOpen, setBatchOpen] = useState(false);
  const [batch, setBatch] = useState<{
    /** 本批目标所属的治理接口。 */
    base: string;
    /** 受理后可继续读取的批量任务。 */
    run: BatchRun;
  }>();
  const [batchSuggestion, setBatchSuggestion] = useState<GenerationTarget>();
  const currentBatch = batch?.base === base ? batch.run : undefined;
  const columns = useQuery({
    queryKey: ['governance', source, 'columns', id, fieldQuery],
    enabled: Boolean(object.data) && tab === 'columns',
    // 确认定位仅对本次导航有效，日后再次确认同一字段要按最新结构重新找页。
    gcTime: fieldQuery.locateId ? 0 : undefined,
    queryFn: async ({ client, queryKey, signal }) => {
      // 已定位的列表刷新时只重读实际页，切换搜索或翻页会取消原查询。
      const cached = fieldQuery.locateId
        ? client.getQueryData<Page<ColumnRow>>(queryKey)
        : undefined;
      let pageNum = cached?.pageNum ?? fieldQuery.pageNum;
      while (true) {
        // 同一关键词下，全部字段按来源顺序包含待处理字段，目标不会早于原页。
        const page = await api<Page<ColumnRow>>(
          base +
            '/columns?' +
            queryString({ keyword: fieldTerm, status: fieldState, pageNum, pageSize: 20 }),
          { signal },
        );
        if (
          !fieldQuery.locateId ||
          cached ||
          page.items.some((row) => row.target.targetId === fieldQuery.locateId) ||
          pageNum * page.pageSize >= page.total
        ) {
          // 普通查询、已命中或已到末页时直接展示真实结果，不强行开放编辑器。
          return page;
        }
        pageNum += 1;
      }
    },
  });
  // 移除待办不在当前结构的字段接口里，按原名参与搜索，同一字段只保留一个入口。
  const keyword = fieldTerm.trim().toLowerCase();
  const removed = (object.data?.pendingImpacts ?? [])
    .filter(
      (impact) =>
        impact.kind === 'REMOVAL' &&
        impact.target.kind === 'COLUMN' &&
        fieldState !== 'CONFIRMED' &&
        impact.targetName.toLowerCase().includes(keyword),
    )
    .filter(
      (impact, index, all) =>
        all.findIndex((candidate) => candidate.target.targetId === impact.target.targetId) ===
        index,
    );
  const filtered = Boolean(keyword) || fieldState !== 'ALL';
  const hasFields = Boolean(columns.data?.items.length || removed.length);
  const matchesChoice =
    columns.data?.items.some((row) => row.target.targetId === choice) ||
    removed.some((row) => row.target.targetId === choice);
  // 未筛选时允许按链接定位其他页的字段；筛选期间只展示当前结果中的明确选择。
  const hideEditor =
    tab === 'columns' &&
    (choice === 'table' ||
      (filtered ? !columns.isSuccess || !matchesChoice : columns.isSuccess && !hasFields));
  const historyAllowed = ['governance.edit', 'governance.confirm', 'governance.supplement'].some(
    (right) => allowed(session, right),
  );

  /**
   * 解除筛选时从第一页展示全部字段，定向跳转的焦点由目标条目接收。
   */
  const resetFieldFilters = useCallback(() => {
    setFieldQuery({ keyword: '', status: 'ALL', pageNum: 1 });
  }, []);

  /**
   * 主动清空条件或取消切换时回到搜索框，原编辑器保留未提交输入。
   */
  const clearFieldFilters = useCallback(() => {
    resetFieldFilters();
    fieldSearch.current?.focus();
  }, [resetFieldFilters]);

  useLayoutEffect(() => {
    // 路由通过未保存拦截后才处理定向跳转。每次只核对一次，后续输入仍由用户控制。
    if (
      navigationType === 'POP' ||
      governanceReviewPath !== itemPath ||
      tab !== 'columns' ||
      checkedReview.current === location.key ||
      !columns.isSuccess
    )
      return;
    checkedReview.current = location.key;
    if (filtered && !matchesChoice) resetFieldFilters();
  }, [
    navigationType,
    governanceReviewPath,
    itemPath,
    tab,
    location.key,
    columns.isSuccess,
    filtered,
    matchesChoice,
    resetFieldFilters,
  ]);

  useLayoutEffect(() => {
    // 定向进入和切换字段时，仅滚动字段列表，独立编辑区与键盘焦点保持原位。
    const list = fieldList.current;
    const current = list?.querySelector<HTMLButtonElement>('[aria-current="true"]');
    if (!list || !current) return;

    /**
     * 正文加载完成或窗口缩小时，重新按导航的实际可见高度定位当前项。
     */
    const reveal = () => {
      const viewport = list.getBoundingClientRect();
      const row = current.getBoundingClientRect();
      if (row.top < viewport.top) {
        // 当前项在上方时只补齐上边缘。
        list.scrollTop += Math.floor(row.top - viewport.top);
      } else if (row.bottom > viewport.bottom) {
        // 当前项在下方时只补齐下边缘。
        list.scrollTop += Math.ceil(row.bottom - viewport.bottom);
      }
    };
    reveal();
    const observer = new ResizeObserver(reveal);
    observer.observe(list);
    return () => observer.disconnect();
  }, [tab, choice, columns.data, object.data?.pendingImpacts]);

  useEffect(() => {
    // 只有主动前往的下一项真实打开时交接；回退刷新不重播。
    if (
      navigationType === 'POP' ||
      governanceReviewPath !== itemPath ||
      hideEditor ||
      !item.isSuccess ||
      handledReview.current === location.key
    )
      return;
    const heading = editorContent.current?.querySelector<HTMLElement>(
      '[data-governance-review-heading]',
    );
    if (!heading) return;
    const field = fieldList.current?.querySelector<HTMLButtonElement>('[aria-current="true"]');
    handledReview.current = location.key;
    if (field) playGovernanceCue(field, 'highlight');
    playGovernanceCue(heading.parentElement, 'arrival');
    if (document.activeElement === document.body) {
      // 仅将焦点交给可见目标，筛选条件之外的条目继续等待用户选择。
      (field ?? heading).focus({ preventScroll: true });
    }
  }, [governanceReviewPath, hideEditor, item.isSuccess, itemPath, location.key, navigationType]);

  /**
   * 底部返回与面包屑使用相同的原列表或统计位置。
   */
  function back() {
    navigate(parent?.url ?? '/governance', { state: parent?.state });
  }

  /**
   * 用 URL 保留字段和页签。编辑器的拦截器在切换时保护未保存输入。
   */
  function choose(target: Target | string, directed = false) {
    const next = new URLSearchParams(params);
    const entry =
      typeof target === 'string' ? target : target.kind === 'TABLE' ? 'table' : target.targetId;
    next.set('entry', entry);
    if (entry !== 'table') {
      // 表说明使用自己的入口，字段页记住最后选中的字段。
      next.set('field', entry);
    }
    // 根据新目标自动打开表说明或字段区域。
    next.delete('section');
    const reviewKey = entry === 'table' ? 'TABLE/' + id : 'COLUMN/' + entry;
    setParams(next, {
      state: directed ? { ...state, governanceReviewPath: base + '/items/' + reviewKey } : state,
    });
  }

  /**
   * 在当前对象中回到实际可办理的下一项。
   */
  function next() {
    // 只有用户主动点击时才进入最新待办。
    if (pendingTarget) choose(pendingTarget, true);
  }

  /**
   * 确认后仅解除待处理限制，按稳定编号定位同一关键词下的字段。
   */
  function keepConfirmedColumn() {
    setFieldQuery((current) => {
      // 确认回读期间用户如果已更改筛选或翻页，不再干预新选择。
      if (current !== fieldQuery) return current;
      return { ...current, status: 'ALL', locateId: choice };
    });
  }

  /**
   * 手动翻页保留关键词和状态，结束确认后的自动定位。
   */
  function changeFieldPage(pageNum: number) {
    setFieldQuery({ keyword: fieldTerm, status: fieldState, pageNum });
  }

  /**
   * 切换字段区先定位实际待办字段，无待办则读取第一个真实字段。
   */
  async function switchTab(next: string) {
    firstColumn.current?.abort();
    if (next === 'columns' && choice === 'table') {
      const previous = params.get('field');
      if (previous) {
        choose(previous);
        return;
      }
      if (pendingTarget?.kind === 'COLUMN') {
        choose(pendingTarget);
        return;
      }
      const lookup = new AbortController();
      firstColumn.current = lookup;
      try {
        const page = await api<Page<ColumnRow>>(base + '/columns?pageSize=1', {
          signal: lookup.signal,
        });
        if (lookup.signal.aborted) return;
        if (page.items[0]) {
          choose(page.items[0].target);
          return;
        }
      } catch (error) {
        // 读取失败保留当前编辑区，允许原入口重试；主动取消不报错。
        if (!lookup.signal.aborted) void message.error(readErrorMessage(error as Error));
        return;
      }
    }
    const replacement = new URLSearchParams(params);
    replacement.set('section', next);
    replacement.set('entry', next === 'table' ? 'table' : choice);
    if (choice !== 'table') replacement.set('field', choice);
    replacement.delete('candidate');
    replacement.delete('candidatePage');
    setParams(replacement, { state });
  }

  /**
   * 从全表状态定位到对应候选及其分页位置。
   */
  function openCandidate(kind: DiscoveryKind, candidate: string, page: number) {
    const next = new URLSearchParams(params);
    next.set('section', kind === 'RELATION' ? 'relations' : 'metrics');
    next.set('candidate', candidate);
    next.set('candidatePage', String(page));
    setParams(next, { state });
  }

  /**
   * 从批次结果进入对应治理条目，继续使用当前编辑区的离开保护。
   */
  function viewBatchResult(result: GenerationTarget) {
    setBatchOpen(false);
    if (result.discoveryKind) {
      // 发现结果持久化为候选，交回同一对象的人工审核页签。
      void switchTab(result.discoveryKind === 'RELATION' ? 'relations' : 'metrics');
    } else {
      // 只有切到匹配条目后才显示建议差异。
      setBatchSuggestion(result);
      if (
        !sameGovernanceTarget(item.data?.target, result.target) ||
        hideEditor ||
        tab === 'basis' ||
        discoveryKind
      ) {
        choose(result.target, true);
      }
    }
  }

  if (!id || !source) {
    return (
      <Alert
        type="warning"
        title="请先选择治理数据源"
        action={
          <Button onClick={back}>
            {parent?.label === '治理概览' ? '返回治理概览' : '返回工作台'}
          </Button>
        }
      />
    );
  }

  const suggestReason = object.data?.tableEntry.actions.suggestUnavailableReason;
  return (
    <section className="record-page gov-detail" aria-label="表治理详情">
      {/* 保留正式后台侧栏、返回位置和当前业务源。 */}
      <ReadState
        loading={object.isPending}
        error={object.error}
        retry={() => void object.refetch()}
      >
        {object.data && (
          <section className="panel gov-detail-panel">
            <header className="gov-detail-heading">
              <div className="gov-object-name">
                <h1>{object.data.qualifiedName}</h1>
                <small>{object.data.sourceName}</small>
              </div>
              {object.data.pendingFactCount > 0 && (
                <Tag color="orange">来源事实待核实 {object.data.pendingFactCount} 项</Tag>
              )}
              <Space wrap>
                {(currentBatch || object.data.tableEntry.actions.canSuggest) && (
                  <>
                    {suggestReason && <small>{suggestReason}</small>}
                    <Button
                      disabled={Boolean(suggestReason && !currentBatch)}
                      onClick={() => setBatchOpen(true)}
                    >
                      {currentBatch ? '批量生成结果' : '批量生成 AI 建议'}
                    </Button>
                  </>
                )}
                {source && allowed(session, 'knowledge.view') && (
                  <Button onClick={() => navigate('/knowledge?' + queryString({ source }))}>
                    知识文档
                  </Button>
                )}
              </Space>
            </header>
            {/* 关闭弹窗后可在当前详情重新打开已接收批次。 */}
            {batchOpen && (
              <GovernanceBatch
                key={base}
                base={base}
                source={source}
                object={object.data}
                run={currentBatch}
                accepted={(run) => setBatch(run ? { base, run } : undefined)}
                onView={viewBatchResult}
                close={() => setBatchOpen(false)}
              />
            )}
            {object.data.pendingFactCount > 0 && allowed(session, 'collections.view') && (
              <Alert
                className="gov-source-alert"
                type="info"
                title="在结构变化中查看或核实来源"
                action={
                  <Button
                    type="link"
                    onClick={() =>
                      navigate(
                        '/catalog?' +
                          queryString({
                            source,
                            tab: 'changes',
                            objectId: id,
                          }),
                      )
                    }
                  >
                    查看结构变化
                  </Button>
                }
              />
            )}
            <Tabs
              activeKey={tab}
              onChange={(value) => {
                void switchTab(value);
              }}
              items={[
                { key: 'table', label: '表说明' },
                { key: 'columns', label: '字段' },
                { key: 'relations', label: '关联' },
                { key: 'metrics', label: '指标' },
                ...(historyAllowed ? [{ key: 'basis', label: '状态与依据' }] : []),
              ]}
            />
            {/* 字段导航并排布置，待复核的移除字段按实际来源保留独立入口。 */}
            <div className="gov-detail-area">
              {discoveryKind ? (
                <GovernanceDiscoveryPanel
                  key={base + discoveryKind + (params.get('candidate') ?? '')}
                  kind={discoveryKind}
                  source={source}
                  path={base + '/candidates'}
                  canCreate={object.data.tableEntry.actions.canEdit}
                  suggestReason={suggestReason}
                  initialCandidate={params.get('candidate') ?? undefined}
                  initialPage={Number(params.get('candidatePage')) || 1}
                />
              ) : (
                <div className={tab === 'columns' ? 'gov-split' : 'gov-single'}>
                  {tab === 'basis' && (
                    <GovernanceStatus
                      base={base}
                      object={object.data}
                      choose={(target) => choose(target, true)}
                      openCandidate={openCandidate}
                    />
                  )}
                  {tab === 'columns' && (
                    <nav className="gov-column-nav" aria-label="字段导航">
                      <Input
                        ref={fieldSearch}
                        aria-label="字段名或原注释"
                        placeholder="字段名或原注释"
                        allowClear={inputClear}
                        prefix={<SearchOutlined aria-hidden />}
                        value={fieldTerm}
                        onChange={(event) => {
                          // 新搜索回到第一页，原选择仅在命中时可编辑。
                          setFieldQuery({
                            keyword: event.target.value,
                            status: fieldState,
                            pageNum: 1,
                          });
                        }}
                      />
                      {/* 分段控件等宽排列，选中样式与键盘焦点分别表达。 */}
                      <Segmented
                        className="gov-state-filter"
                        aria-label="字段状态"
                        block
                        size="small"
                        value={fieldState}
                        onChange={(value) => {
                          // 状态筛选与关键词取交集。
                          setFieldQuery({ keyword: fieldTerm, status: value, pageNum: 1 });
                        }}
                        options={[
                          { label: '全部', value: 'ALL' },
                          { label: '待处理', value: 'PENDING' },
                          { label: '已确认', value: 'CONFIRMED' },
                        ]}
                      />
                      <ReadState
                        loading={columns.isPending}
                        error={columns.error}
                        retry={() => void columns.refetch()}
                      >
                        <div className="gov-column-list" ref={fieldList}>
                          {columns.data?.items.map((column) => (
                            <button
                              key={column.target.targetId}
                              type="button"
                              aria-current={choice === column.target.targetId ? 'true' : undefined}
                              onClick={() => choose(column.target)}
                              className="gov-column-button"
                            >
                              <span>{column.name}</span>
                              <small>{column.sourceComment || column.nativeType}</small>
                              {column.pendingReview && <Tag color="orange">待复核</Tag>}
                            </button>
                          ))}
                          {removed.map((impact) => (
                            <button
                              type="button"
                              key={impact.impactId}
                              className="gov-column-button"
                              aria-current={choice === impact.target.targetId ? 'true' : undefined}
                              onClick={() => choose(impact.target)}
                            >
                              <span>{impact.targetName}</span>
                              <Tag color="red">已移除</Tag>
                            </button>
                          ))}
                        </div>
                        {columns.data && columns.data.total > columns.data.pageSize && (
                          <Space size="small" className="gov-column-pages">
                            <Button
                              size="small"
                              aria-label="字段上一页"
                              disabled={columns.data.pageNum <= 1}
                              onClick={() => changeFieldPage(columns.data!.pageNum - 1)}
                            >
                              上一页
                            </Button>
                            <Button
                              size="small"
                              aria-label="字段下一页"
                              disabled={
                                columns.data.pageNum * columns.data.pageSize >= columns.data.total
                              }
                              onClick={() => changeFieldPage(columns.data!.pageNum + 1)}
                            >
                              下一页
                            </Button>
                          </Space>
                        )}
                      </ReadState>
                    </nav>
                  )}
                  {/* 空态只占用正文栏，搜索框和状态筛选始终可用。 */}
                  {hideEditor && columns.isSuccess && (
                    <div className="gov-content selection-empty" role="status">
                      <Empty
                        image={Empty.PRESENTED_IMAGE_SIMPLE}
                        description={
                          hasFields ? '请选择字段' : filtered ? '没有匹配的字段' : '暂无字段'
                        }
                      >
                        {filtered && <Button onClick={clearFieldFilters}>清空条件</Button>}
                      </Empty>
                    </div>
                  )}
                  {/* 保持编辑器挂载以保留草稿和离开保护，隐藏时同时移出键盘交互。 */}
                  <div
                    ref={editorContent}
                    hidden={hideEditor}
                    inert={hideEditor}
                    className={
                      tab === 'basis'
                        ? 'gov-content gov-history-content'
                        : 'gov-content gov-edit-content'
                    }
                  >
                    <ReadState
                      error={item.error}
                      loading={item.isPending}
                      retry={() => void item.refetch()}
                    >
                      {item.data &&
                        (tab === 'basis' ? (
                          <GovernanceHistory
                            source={source}
                            path={itemPath}
                            name={item.data.displayName}
                            item={item.data}
                          />
                        ) : (
                          <GovernanceEditor
                            key={itemPath}
                            object={object.data}
                            onResume={hideEditor && filtered ? clearFieldFilters : undefined}
                            onConfirmed={
                              tab === 'columns' && fieldState === 'PENDING'
                                ? keepConfirmedColumn
                                : undefined
                            }
                            item={item.data}
                            source={source}
                            path={itemPath}
                            name={item.data.displayName}
                            nativeType={item.data.nativeType ?? undefined}
                            sourceComment={item.data.sourceComment}
                            suggestionRequest={
                              sameGovernanceTarget(batchSuggestion?.target, item.data.target)
                                ? batchSuggestion?.requestId
                                : undefined
                            }
                            onSuggestionClose={() => setBatchSuggestion(undefined)}
                            next={
                              pendingTarget &&
                              !sameGovernanceTarget(pendingTarget, item.data.target)
                                ? next
                                : undefined
                            }
                          />
                        ))}
                    </ReadState>
                  </div>
                </div>
              )}
            </div>
          </section>
        )}
      </ReadState>
    </section>
  );
}

/**
 * 状态与依据在当前条目展示真实来源处理与历史。
 */
function GovernanceHistory({
  source,
  path,
  name,
  item,
}: {
  /** 当前条目所属的数据源。 */
  source: string;
  /** 读取历史修订的条目地址。 */
  path: string;
  /** 展示的治理对象名称。 */
  name: string;
  /** 当前定义与历史版本的对照基准。 */
  item: Item;
}) {
  const [page, setPage] = useState(1);
  const [revision, setRevision] = useState<number>();
  const history = useQuery({
    queryKey: ['governance', source, 'history', path, page],
    queryFn: () => api<Page<History>>(path + '/history?' + queryString({ pageNum: page })),
  });
  const resolved = item.gaps.filter((gap) => gap.state === 'RESOLVED');
  if (history.isSuccess && history.data.total === 0 && resolved.length === 0) return null;
  return (
    <section className="gov-history" aria-label="当前条目记录">
      <h2>{name} · 办理记录</h2>
      {/* 核清记录保留实际问题和人工结论。 */}
      {resolved.map((gap) => (
        <div className="gov-history-row" key={gap.gapId}>
          <span>{gap.question}</span>
          <span>{gap.resolution}</span>
        </div>
      ))}
      <ReadState
        loading={history.isPending}
        error={history.error}
        retry={() => void history.refetch()}
      >
        {history.data?.items.map((row) => (
          <div className="gov-history-row" key={row.kind + row.id}>
            <strong>
              {row.kind === 'REVISION'
                ? '保存草稿'
                : row.action === 'ACK_REMOVAL'
                  ? '确认移除处理'
                  : '确认治理'}
            </strong>
            <small>{displayTime(row.occurredAt)}</small>
            {row.revision && (
              <Button type="link" onClick={() => setRevision(row.revision!)}>
                第 {row.revision} 版
              </Button>
            )}
          </div>
        ))}
        {history.data && history.data.total > history.data.pageSize && (
          <Space>
            <Button
              disabled={history.data.pageNum === 1}
              onClick={() => setPage(history.data!.pageNum - 1)}
            >
              上一页
            </Button>
            <Button
              disabled={history.data.pageNum * history.data.pageSize >= history.data.total}
              onClick={() => setPage(history.data!.pageNum + 1)}
            >
              下一页
            </Button>
          </Space>
        )}
      </ReadState>
      {revision && (
        <HistoryDrawer
          path={path}
          name={name}
          revision={revision}
          close={() => setRevision(undefined)}
        />
      )}
    </section>
  );
}

/**
 * 历史只读抽屉使用固定修订回读当时真实内容。
 */
function HistoryDrawer({
  name,
  path,
  revision,
  close,
}: {
  /** 所属表或字段名称，打开抽屉后仍能定位原对象。 */
  name: string;
  /** 当前条目的历史接口。 */
  path: string;
  /** 正在回看的确切修订。 */
  revision: number;
  /** 关闭修订并返回原历史列表。 */
  close: () => void;
}) {
  useReturnFocus();
  const result = useQuery({
    queryKey: ['governance-history-detail', path, revision],
    queryFn: () => api<Page<History>>(path + '/history?' + queryString({ revision })),
  });
  const detail = result.data?.items.find((record) => record.detail)?.detail;
  return (
    <Drawer
      title={name + ' · 第 ' + revision + ' 版'}
      open
      size={600}
      onClose={close}
      rootClassName="record-drawer"
    >
      {/* 历史内容按可披露的原记录回读。 */}
      <ReadState
        loading={result.isPending}
        error={result.error}
        retry={() => void result.refetch()}
      >
        {detail && (
          <Descriptions
            column={1}
            items={Object.entries(detail.content).map(([field, value]) => ({
              key: field,
              label: definitionLabel(field),
              children: <span className="gov-pre-line">{definitionValue(field, value)}</span>,
            }))}
          />
        )}
      </ReadState>
    </Drawer>
  );
}
