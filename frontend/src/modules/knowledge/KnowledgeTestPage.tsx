import { PlusOutlined, SearchOutlined } from '@ant-design/icons';
import { Alert, Button, Form, Input, Pagination, Select, Space, Tabs, Tag } from 'antd';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Link, useLocation, useNavigate } from 'react-router';
import { workspaceParent } from '../../app/workspaceParent';
import {
  inputClear,
  renderPageItem,
  selectSearchIcon,
  useAppFeedback,
} from '../../shared/controlAccessibility';
import { IntegerField } from '../../shared/IntegerField';
import { api, ApiError, mutation, queryString } from '../../shared/api';
import { optionPages } from '../../shared/optionPages';
import { ReadAccessDenied, ReadState, readErrorMessage } from '../../shared/Records';
import { RecordTable } from '../../shared/RecordTable';
import { allowed, useSession } from '../../shared/session';
import { SourcePicker, SourceUnavailable, useSourceSelection } from '../datasource/CollectionPage';
import type { Page } from '../../shared/contracts';
import type { DocumentChoice, DocumentTestReturn, ReleaseTestReturn } from './types';
import { KnowledgeTestSuggestions } from './KnowledgeTestSuggestions';
import { MetricTestFields } from './MetricTestFields';
import { metricExpected, metricNeeds, type MetricRule, type MetricValues } from './metricTest';
import { useKnowledgeDraft } from './useKnowledgeDraft';
import './knowledge.css';

/** 题单中准备的实际判定条件。 */
type TestInput = {
  /** 题目所属的稳定文档编号。 */
  documentId: string;
  /** 保存本题时绑定的确切文档修订。 */
  documentRevisionId: string;
  /** 待验证的用户提问。 */
  question: string;
  /** 区分能力验证与适用边界。 */
  coverage: 'CAPABILITY' | 'BOUNDARY';
  /** 决定哪些独立期望和执行条件参与审核。 */
  mode: 'NUMERIC' | 'METRIC' | 'EXPLANATION';
  /** 业务指标的计算窗口和固定条件。 */
  metricRule?: MetricRule;
  /** 人工独立准备的业务指标预期。 */
  expectedMetric?: MetricValues;
  /** 数值题应得到的计数。 */
  expectedCount?: number;
  /** 说明题独立判定所需的要点。 */
  expectedExplanation?: string;
  /** 预期问数动作独立审核，不从题干和判定要点推测。 */
  expectedAction?:
    | 'KNOWLEDGE_DELIVERED'
    | 'KNOWLEDGE_INSUFFICIENT'
    | 'WAITING'
    | 'PERMISSION_DENIED'
    | 'OUT_OF_SCOPE';
  /** 用于复核预期的独立数据依据。 */
  evidence?: string;
  /** 数值题使用的实际治理身份和过滤值。 */
  countRule?: {
    /** 计数所用的已确认指标。 */
    metricId?: string;
    /** 统计涉及的已确认关联。 */
    relationId?: string;
    /** 限定分类的治理目标编号。 */
    categoryId?: string;
    /** 实际参与过滤的分类值。 */
    categoryValue?: string;
  };
};

/** 同源题单读取摘要和当前内容。 */
type TestRow = {
  /** 题目的稳定编号。 */
  id: string;
  /** 该题绑定的知识文档编号。 */
  documentId: string;
  /** 本次题目读取时的确认修订，与原题依据分开保留。 */
  confirmedDocument: DocumentChoice | null;
  /** 当前题目修订的题干。 */
  question: string;
  /** 保存与审核前核对的并发版本。 */
  version: number;
  /** 审核动作绑定的题目修订编号。 */
  revisionId: string;
  /** 服务端确认的题目办理状态。 */
  state: 'DRAFT' | 'REVIEWED' | 'REVIEW';
};

/**
 * 同一份题目详情同时用于确定题单范围和渲染编辑器。
 */
type TestDetail = {
  /** 题目、审核状态与关联文档身份。 */
  test: TestRow;
  /** 当次修订保存的判定字段。 */
  content: Omit<TestInput, 'documentId'>;
};

/**
 * 创建与编辑共用的表单上下文，已有题目保留其实际修订。
 */
type TestFormProps = {
  /** 当前题单所属的数据源。 */
  source: string;
  /** 独立详情中显示的来源名称。 */
  sourceName: string;
  /** 绑定当前来源的标准题接口路径。 */
  path: string;
  /** 编辑时沿用读回的题目修订，创建时为空。 */
  current?: TestDetail;
  /** 新题优先沿用列表选中的文档。 */
  preferredDocument?: string;
  /** 历史正文入口独立于表单中的真实题目依据。 */
  historyLink?: ReactNode;
  /** 本次任务、题目或创建入口可选的文档及修订。 */
  documents: DocumentChoice[];
  /** 保存或切换后定位到指定题目。 */
  opened: (id: string, savedDocumentId?: string) => void;
};

/**
 * 题目搜索与文档、状态筛选共同限定题单，不改变题目的实际依据。
 */
type TestFilters = {
  /** 只搜索当前题干。 */
  keyword?: string;
  /** 关联文档的稳定编号。 */
  documentId?: string;
  /** 当前修订的审核状态。 */
  state?: TestRow['state'];
};

/**
 * 题单通过实际已确认修订准备预期和依据。
 */
export function KnowledgeTestPage() {
  const { params, setParams, sources, selected, unavailable } = useSourceSelection('TEST_CASES');
  const location = useLocation();
  const navigate = useNavigate();
  const open = params.get('testId') ?? undefined;
  const [suggesting, setSuggesting] = useState(false);
  const {
    focusTest,
    releaseTestReturn: taskReturn,
    documentTestReturn: origin,
  } = (location.state ?? {}) as {
    /** 返回标准题列表时需要定位的题目编号。 */
    focusTest?: string;
    /** 发布任务限定的文档修订和返回位置。 */
    releaseTestReturn?: ReleaseTestReturn;
    /** 历史文档的阅读位置，只用于返回。 */
    documentTestReturn?: DocumentTestReturn;
  };
  const restored = useRef<string>(undefined);
  const session = useSession();
  const documentFilter = taskReturn?.document.id ?? (params.get('documentId') || undefined);
  const [filters] = Form.useForm<TestFilters>();
  const keyword = params.get('keyword')?.trim() || undefined;
  const state = testStateOptions.find((item) => item.value === params.get('state'))?.value;
  const filtered = Boolean(keyword || state);
  const source = !taskReturn || selected?.id === params.get('source') ? selected?.id : undefined;
  // 发布任务有自己的限定修订。普通题单仅在同源、同文档且有正文查看权限时允许返回。
  const historyLink = !taskReturn &&
    origin &&
    source === origin.source &&
    documentFilter === origin.documentId &&
    allowed(session, 'knowledge.view') && (
      <Link
        to={
          '/knowledge/' +
          origin.documentId +
          '?' +
          queryString({ source, revisionId: origin.revisionId })
        }
        state={origin.state}
      >
        返回历史修订{origin.number ? `（第 ${origin.number} 版）` : ''}
      </Link>
    );
  // 主动查询或翻页只保留上游入口，不能再次聚焦上次查看的题目。
  const listState = taskReturn
    ? { releaseTestReturn: taskReturn }
    : historyLink
      ? { documentTestReturn: origin }
      : null;
  const path = '/knowledge/sources/' + source + '/test-cases';
  const size = Number(params.get('pageSize') ?? 10);
  const page = Number(params.get('pageNum') ?? 1);
  const reviewingQueue = Boolean(open && open !== 'new');
  // 只接受唯一的十进制题号，不能从重复参数中猜选一题或把非法编号拼成其他接口。
  const invalidId =
    params.getAll('testId').length > 1 || (reviewingQueue && !/^[1-9]\d{0,18}$/.test(open ?? ''));
  const detail = useQuery({
    queryKey: ['knowledge-test', source, open],
    enabled: Boolean(source && reviewingQueue && !invalidId),
    // 进入题目后保留当前待审修订，后台校验写入版本。
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: () => api<TestDetail>(path + '/' + open),
  });
  // 详情接口只按来源和题号读取，页面还需核对题单或发布任务限定的文档。
  const loaded = detail.isSuccess && !invalidId ? detail.data : undefined;
  const wrongDocument = loaded && documentFilter && loaded.test.documentId !== documentFilter;
  const current = wrongDocument ? undefined : loaded;
  const activeQuestion = current?.test;
  const queueDocument = documentFilter ?? activeQuestion?.documentId;
  const queuePage = Number(params.get('queuePageNum') ?? (documentFilter ? page : 1));
  const listDocument = reviewingQueue ? queueDocument : documentFilter;
  const listPage = reviewingQueue ? queuePage : page;
  // 题单分页与跨页核对单题始终使用同一组条件。
  const listFilters = { documentId: listDocument, keyword, state };
  const list = useQuery({
    queryKey: ['knowledge-tests', source, listPage, size, listFilters],
    enabled: Boolean(source && (!reviewingQueue || queueDocument)),
    queryFn: () =>
      api<Page<TestRow>>(
        path +
          '?' +
          queryString({
            pageNum: listPage,
            pageSize: size,
            ...listFilters,
          }),
      ),
  });
  const documents = useQuery({
    queryKey: ['knowledge-test-documents', source],
    enabled: Boolean(source) && !taskReturn && !reviewingQueue,
    queryFn: ({ signal }) => optionPages<DocumentChoice>(path + '/document-options', signal),
  });
  // 发布任务指定修订优先，已有题目独立使用详情中的同源文档，只有选题和新建需要完整选项。
  const bound = taskReturn?.document ?? activeQuestion?.confirmedDocument;
  const docChoices = taskReturn || reviewingQueue ? (bound ? [bound] : []) : (documents.data ?? []);
  const suggestionDocuments = documentFilter
    ? docChoices.filter((doc) => doc.id === documentFilter)
    : docChoices;
  const maySuggest = allowed(session, 'test-cases.edit') && allowed(session, 'knowledge.view');
  const queueName = docChoices.find((doc) => doc.id === queueDocument)?.title;
  const queueRows = list.data?.items ?? [];
  // 已有题目只依赖详情，新题才依赖文档选项。每次失败只在所属区域处理。
  const editorRead = reviewingQueue ? detail : taskReturn ? undefined : documents;
  const unavailableReason = wrongDocument
    ? '该标准题不属于当前文档'
    : invalidId || (detail.error instanceof ApiError && detail.error.code === 404001)
      ? '标准题不存在或当前不可访问'
      : undefined;
  const editorFailed = Boolean(unavailableReason || editorRead?.error);
  // 题目打不开时，有独立可用的文档队列才保留左栏。
  const showQueue =
    reviewingQueue &&
    Boolean(queueDocument) &&
    (!editorFailed || (list.isSuccess && queueRows.length > 0));
  // 总单和单文档队列的页码可能不同。当前页已包含本题或筛选结果已全部加载时无需补查。
  const offPage =
    activeQuestion &&
    activeQuestion.documentId === queueDocument &&
    !queueRows.some((row) => row.id === activeQuestion.id) &&
    (!filtered || (list.data?.total ?? 0) > queueRows.length) &&
    (!state || activeQuestion.state === state);
  // 只有跨页且带关键词才按题号核实，沿用数据库的分词和匹配规则。改题后不能复用旧版本的命中结果。
  const match = useQuery({
    // 保存后由新版本触发核对，避免刷新整个题单时重复核对旧版本。
    queryKey: [
      'knowledge-test-match',
      source,
      listFilters,
      activeQuestion?.id,
      activeQuestion?.version,
    ],
    enabled: Boolean(offPage && keyword && list.isSuccess),
    queryFn: () =>
      api<Page<TestRow>>(
        path +
          '?' +
          queryString({
            ...listFilters,
            testId: activeQuestion?.id,
            pageSize: 1,
          }),
      ),
  });
  const visibleQueue =
    offPage && (!keyword || (match.isSuccess && match.data.items[0]?.id === activeQuestion.id))
      ? [activeQuestion, ...queueRows]
      : queueRows;

  useEffect(() => {
    // 列表从题目或浏览器历史恢复时同步已应用条件，翻页不覆盖尚未提交的输入。
    if (!open && source) {
      filters.setFieldsValue({ keyword: keyword ?? '', documentId: documentFilter, state });
    }
  }, [filters, open, source, keyword, documentFilter, state]);

  /**
   * 筛选从第一页开始。发布任务固定文档，普通入口仅在改选文档时退出历史修订。
   */
  function applyFilters(values: TestFilters) {
    const documentId = taskReturn?.document.id ?? values.documentId;
    setParams(
      queryString({
        source,
        keyword: values.keyword?.trim(),
        documentId,
        state: values.state,
        pageSize: size,
      }),
      { state: documentId === documentFilter ? listState : null },
    );
  }

  /**
   * 空态与工具栏共用清空操作，任务上下文和页容量保持不变。
   */
  function resetFilters() {
    filters.setFieldsValue({ keyword: '', documentId: taskReturn?.document.id, state: undefined });
    applyFilters({});
    filters.focusField('keyword');
  }

  useEffect(() => {
    if (open || !focusTest || !list.isSuccess || restored.current === location.key) return;
    restored.current = location.key;
    // 关闭办理区后恢复题单刚才使用的入口。
    (
      document.getElementById('knowledge-test-open-' + focusTest) ??
      document.getElementById('knowledge-test-open-new')
    )?.focus();
  }, [open, focusTest, list.isSuccess, location.key]);

  /**
   * 同一地址保留题目、来源和筛选，切换由当前编辑器保护。
   */
  function openTest(id: string, replace = false, savedDocumentId?: string) {
    if (id === open) {
      document.getElementById('knowledge-test-heading')?.focus();
      return;
    }
    // 从限定题单新增时可以改选文档。保存成功才切换筛选，取消仍可返回原题单。
    const changedDocument =
      open === 'new' &&
      !taskReturn &&
      documentFilter &&
      savedDocumentId &&
      savedDocumentId !== documentFilter;
    setParams(
      queryString({
        source,
        documentId: changedDocument ? savedDocumentId : documentFilter,
        keyword: changedDocument ? undefined : keyword,
        state: changedDocument ? undefined : state,
        pageNum: changedDocument ? 1 : page,
        pageSize: size,
        testId: id,
        queuePageNum: reviewingQueue ? queuePage : undefined,
      }),
      { replace, state: changedDocument ? null : location.state },
    );
  }

  /**
   * 重选来源时退出原题目和任务范围，避免沿用旧文档修订。
   */
  function chooseSource(next: string) {
    setSuggesting(false);
    setParams(queryString({ source: next, pageSize: size }));
  }

  /**
   * 失效链接可能没有浏览器历史，沿用面包屑的原题单、筛选、页码和发布任务。
   */
  function returnToList() {
    const parent = workspaceParent('/test-cases', location, session.permissionCodes);
    if (parent) navigate(parent.url, { replace: true, state: parent.state });
  }

  return (
    <div className="record-page">
      {!open && source && selected && (
        <>
          {/* 当前来源和主操作与知识文档列表沿用同一布局。 */}
          <div className="panel ds-toolbar knowledge-source-toolbar knowledge-test-toolbar">
            <SourcePicker
              withLabel
              sources={taskReturn ? [selected] : sources.data}
              selected={selected}
              choose={chooseSource}
            />
            {/* 历史入口标明全量范围，不将题单误解为某版的验证记录。 */}
            {historyLink && (
              <div className="knowledge-test-origin">
                <span>{filtered ? '相关标准题' : '全部相关标准题'}</span>
                {historyLink}
              </div>
            )}
            {/* 办理相关题后直接回到原任务，本页仍沿用题单工具栏。 */}
            <Space size={8} wrap>
              {taskReturn && allowed(session, 'releases.view') && (
                <Button
                  onClick={() =>
                    navigate('/releases/' + taskReturn.taskId + taskReturn.search, {
                      state: { releaseFocus: 'release-prepare-tests' },
                    })
                  }
                >
                  返回发布任务
                </Button>
              )}
              {allowed(session, 'test-cases.edit') && (
                <Button
                  id="knowledge-test-open-new"
                  type="primary"
                  icon={<PlusOutlined aria-hidden="true" />}
                  onClick={() => openTest('new')}
                  disabled={!docChoices.length || selected.lifecycle !== 'ENABLED'}
                >
                  新增标准题
                </Button>
              )}
              {maySuggest && (
                <Button
                  onClick={() => setSuggesting(true)}
                  disabled={!suggestionDocuments.length || selected.lifecycle !== 'ENABLED'}
                >
                  生成候选题
                </Button>
              )}
            </Space>
          </div>
          {/* 按表头顺序排列查询条件，选择文档或状态立即应用，题干支持回车查询。 */}
          <div className="panel query-panel compact-query knowledge-list-filters">
            <Form
              form={filters}
              layout="inline"
              onFinish={applyFilters}
              onValuesChange={(changed, values) => {
                // 输入关键词时仅修改草稿，两类下拉选择与查询按钮共用提交逻辑。
                if ('documentId' in changed || 'state' in changed) applyFilters(values);
              }}
            >
              <Form.Item name="keyword">
                <Input
                  aria-label="题目关键词"
                  placeholder="题目关键词"
                  prefix={<SearchOutlined aria-hidden />}
                  allowClear={inputClear}
                  maxLength={300}
                />
              </Form.Item>
              <Form.Item name="documentId">
                <Select
                  aria-label="关联文档"
                  showSearch={{ searchIcon: selectSearchIcon, optionFilterProp: 'label' }}
                  placeholder="全部文档"
                  allowClear={!taskReturn}
                  options={docChoices.map((doc) => ({ value: doc.id, label: doc.title }))}
                  loading={documents.isLoading}
                  disabled={!!taskReturn || !docChoices.length}
                />
              </Form.Item>
              <Form.Item name="state" className="status-query">
                <Select
                  aria-label="题目状态"
                  placeholder="全部状态"
                  allowClear
                  options={testStateOptions}
                />
              </Form.Item>
              <Space>
                <Button htmlType="submit">查询</Button>
                <Button onClick={resetFilters}>重置</Button>
              </Space>
            </Form>
          </div>
          {/* 标准题建议沿用当前文档筛选，采纳后从原题单打开草稿。 */}
          {maySuggest && suggesting && suggestionDocuments.length > 0 && (
            <KnowledgeTestSuggestions
              key={`${source}:${documentFilter ?? ''}`}
              source={source}
              documents={suggestionDocuments}
              close={() => setSuggesting(false)}
              openTest={(id) => {
                setSuggesting(false);
                openTest(id);
              }}
            />
          )}
        </>
      )}
      <ReadState
        error={sources.error}
        loading={sources.isPending}
        retry={() => void sources.refetch()}
      >
        {source && selected ? (
          <>
            {open ? (
              <div
                className={showQueue ? 'panel knowledge-test-workspace' : 'knowledge-test-editor'}
              >
                {showQueue && (
                  <aside className="knowledge-test-queue" aria-label="题目队列">
                    <header>
                      <h2>{filtered ? '筛选结果' : historyLink ? '全部相关标准题' : '关联题目'}</h2>
                      {list.data && <span>共 {list.data.total} 道</span>}
                    </header>
                    {queueName && (
                      <p className="knowledge-queue-document cell-text" title={queueName}>
                        {queueName}
                      </p>
                    )}
                    <ReadState
                      loading={list.isPending}
                      error={list.error}
                      retry={() => void list.refetch()}
                    >
                      <nav aria-label="切换标准题">
                        {visibleQueue.map((row) => (
                          <button
                            type="button"
                            key={row.id}
                            aria-current={open === row.id ? 'true' : undefined}
                            onClick={() => openTest(row.id)}
                          >
                            <strong>{row.question}</strong>
                            <span>{testStates[row.state]}</span>
                          </button>
                        ))}
                        {list.data?.total === 0 && (
                          <p className="knowledge-action-note">暂无相关题目</p>
                        )}
                      </nav>
                      {(list.data?.total ?? 0) > size && (
                        <Pagination
                          itemRender={renderPageItem}
                          current={list.data?.pageNum ?? queuePage}
                          pageSize={size}
                          total={list.data?.total}
                          showSizeChanger={false}
                          simple={{ readOnly: true }}
                          onChange={(pageNum) => {
                            // 队列分页独立，面包屑回到原题单的页码。
                            const next = new URLSearchParams(params);
                            next.set('queuePageNum', String(pageNum));
                            setParams(next, { state: location.state });
                          }}
                        />
                      )}
                    </ReadState>
                  </aside>
                )}
                <div className={editorFailed ? 'knowledge-test-failure' : 'knowledge-test-editor'}>
                  {/* 不存在或不可访问时保留返回入口，临时读取失败仍可重试原请求。 */}
                  {unavailableReason ? (
                    <ReadAccessDenied title={unavailableReason} />
                  ) : (
                    <ReadState
                      loading={editorRead?.isPending}
                      error={editorRead?.error ?? null}
                      retry={() => void editorRead?.refetch()}
                    >
                      {(open === 'new' || current) && (
                        <TestForm
                          key={source + ':' + open + ':' + (current?.test.revisionId ?? '')}
                          source={source}
                          sourceName={selected.name}
                          path={path}
                          current={current}
                          historyLink={historyLink}
                          documents={docChoices}
                          preferredDocument={documentFilter}
                          opened={(id, savedDocumentId) => openTest(id, true, savedDocumentId)}
                        />
                      )}
                    </ReadState>
                  )}
                  {editorFailed && <Button onClick={returnToList}>返回题单</Button>}
                </div>
              </div>
            ) : (
              <section className="panel records-panel knowledge-records" aria-label="标准题列表">
                <RecordTable
                  rowKey="id"
                  dataSource={list.data?.items}
                  loading={list.isPending}
                  error={list.error}
                  retry={() => void list.refetch()}
                  emptyDescription={
                    !docChoices.length && !documents.isPending && !documents.error
                      ? '确认关联文档后可新增标准题'
                      : '暂无标准题'
                  }
                  filtered={filtered || (!taskReturn && Boolean(documentFilter))}
                  onReset={resetFilters}
                  tableLayout="fixed"
                  flexibleColumns={[0, 1]}
                  columns={[
                    {
                      title: '题目',
                      // 为状态和固定操作列保留窄桌面宽度，较宽窗口由表格分配余量。
                      width: 300,
                      dataIndex: 'question',
                      render: (name, row) => (
                        <Button
                          type="link"
                          id={'knowledge-test-open-' + row.id}
                          className="knowledge-record-link"
                          title={name as string}
                          aria-current={open === row.id ? 'true' : undefined}
                          onClick={() => openTest(row.id)}
                        >
                          {name}
                        </Button>
                      ),
                    },
                    {
                      title: '关联文档',
                      width: 192,
                      render: (_, row) =>
                        (taskReturn?.document.id === row.documentId
                          ? taskReturn.document.title
                          : row.confirmedDocument?.title) ?? '—',
                    },
                    {
                      title: '状态',
                      width: 104,
                      render: (_, row) => (
                        <Tag color={row.state === 'REVIEWED' ? 'success' : undefined}>
                          {testStates[row.state]}
                        </Tag>
                      ),
                    },
                    {
                      title: '操作',
                      width: 112,
                      fixed: 'right',
                      className: 'record-actions-cell',
                      render: (_, row) => (
                        <Button type="link" onClick={() => openTest(row.id)}>
                          {row.state !== 'REVIEWED' && allowed(session, 'test-cases.review')
                            ? '核对'
                            : '查看'}
                        </Button>
                      ),
                    },
                  ]}
                  pagination={{
                    current: page,
                    pageSize: size,
                    total: list.data?.total,
                    onChange: (pageNum, pageSize) =>
                      setParams(
                        queryString({
                          source,
                          keyword,
                          documentId: documentFilter,
                          state,
                          pageNum,
                          pageSize,
                        }),
                        { state: listState },
                      ),
                  }}
                />
              </section>
            )}
            {!open && !taskReturn && documents.error && (
              <Alert type="error" title={readErrorMessage(documents.error)} />
            )}
          </>
        ) : (
          <SourceUnavailable {...unavailable} choose={chooseSource} />
        )}
      </ReadState>
    </div>
  );
}

/**
 * 同一表单分别执行保存和审核，期望条件始终可独立回看。
 */
function TestForm({
  source,
  sourceName,
  path,
  current,
  documents,
  preferredDocument,
  historyLink,
  opened,
}: TestFormProps) {
  const session = useSession();
  const { message } = useAppFeedback();
  const cache = useQueryClient();
  const [form] = Form.useForm<TestInput>();
  const draft = useKnowledgeDraft();
  const heading = useRef<HTMLHeadingElement>(null);
  const initial: Partial<TestInput> = current
    ? { ...current.content, documentId: current.test.documentId }
    : { mode: 'NUMERIC', coverage: 'CAPABILITY', documentId: preferredDocument };
  const mode = Form.useWatch('mode', form) ?? initial.mode;
  const docId = Form.useWatch('documentId', form) ?? initial.documentId;
  const editRevision =
    Form.useWatch('documentRevisionId', { form, preserve: true }) ?? initial.documentRevisionId;
  const doc = documents.find(({ id }) => id === docId);
  const revisionId = current ? editRevision : doc?.revisionId;
  const outdated = Boolean(current && doc && revisionId !== doc.revisionId);
  const [error, setError] = useState<Error>();
  const [step, setStep] = useState(current ? 'expected' : 'scope');
  const commandRef = useRef<{
    /** 用于判定保存或审核输入是否变化的快照。 */
    body: string;
    /** 相同题目操作重试时沿用的命令。 */
    id: string;
  }>(undefined);
  const editing = allowed(session, 'test-cases.edit');
  const reviewing = allowed(session, 'test-cases.review');
  const basis = useQuery({
    queryKey: ['knowledge-test-basis', source, doc?.id, revisionId],
    enabled: Boolean(doc && revisionId && mode !== 'EXPLANATION' && !outdated),
    queryFn: () =>
      api<
        {
          /** 当前文档所引用的治理目标编号。 */
          id: string;
          /** 区分指标、关联和字段依据。 */
          kind: string;
          /** 题目条件选择器显示的依据名称。 */
          label: string;
        }[]
      >(path + '/document-options/' + doc?.id + '/facts?' + queryString({ revisionId })),
  });
  const save = useMutation({
    onMutate: draft.startWrite,
    mutationFn: async (input: {
      /** 区分保存草稿与提交审核。 */
      action: 'save' | 'review';
      /** 保存时填写的题目条件及独立期望。 */
      values?: TestInput;
    }) => {
      const review = input.action === 'review';
      const payload = review
        ? { expectedVersion: current?.test.version, revisionId: current?.test.revisionId }
        : {
            ...input.values,
            expectedCount:
              input.values?.mode === 'NUMERIC' ? input.values.expectedCount : undefined,
            expectedAction:
              input.values?.mode === 'EXPLANATION' ? input.values.expectedAction : undefined,
            expectedExplanation:
              input.values?.mode === 'EXPLANATION' ? input.values.expectedExplanation : undefined,
            countRule: input.values?.mode === 'NUMERIC' ? input.values?.countRule : undefined,
            metricRule: input.values?.mode === 'METRIC' ? input.values.metricRule : undefined,
            expectedMetric:
              input.values?.mode === 'METRIC'
                ? metricExpected(input.values.metricRule, input.values.expectedMetric)
                : undefined,
            documentRevisionId: revisionId,
            expectedVersion: current?.test.version,
          };
      const signature = JSON.stringify({ action: input.action, payload });
      if (commandRef.current?.body !== signature) {
        // 重试同一输入继续使用原命令。
        commandRef.current = { body: signature, id: crypto.randomUUID() };
      }
      const url = current ? path + '/' + current.test.id + (review ? '/reviews' : '/draft') : path;
      return mutation(
        url,
        current && !review ? 'PUT' : 'POST',
        payload,
        review ? 'test-cases.review' : 'test-cases.edit',
        commandRef.current.id,
      );
    },
    onSuccess: async (response, input) => {
      draft.finishWrite(true);
      setError(undefined);
      await Promise.all([
        cache.invalidateQueries({ queryKey: ['knowledge-tests', source] }),
        cache.invalidateQueries({ queryKey: ['knowledge-test', source, response.targetId] }),
      ]);
      if (response.targetId) {
        // 用实际提交的文档和回执题号定位，不读取等待回执期间的表单值。
        opened(response.targetId, input.values?.documentId);
      }
      void message.success(input.action === 'review' ? '题目已审核' : '题目草稿已保存');
    },
    onError: (failure, input) => {
      draft.finishWrite(false);
      // 审核拒绝时把计算条件和库内依据留在同一页签。
      if (input.action === 'review' && current?.content.mode !== 'EXPLANATION') setStep('expected');
      setError(failure);
    },
  });

  useEffect(() => {
    // 行内表单打开后定位标题，键盘用户可直接进入当前题。
    heading.current?.focus();
  }, []);

  useEffect(() => {
    // 固定底栏提交后回到可见的错误，窄窗口也能直接读到原因。
    if (error) document.getElementById('knowledge-test-error')?.focus();
  }, [error]);

  /**
   * 只允许选取文档实际采用的类型与确切治理身份。
   */
  function options(kind: string) {
    return (
      basis.data
        ?.filter((fact) => fact.kind === kind)
        .map((fact) => ({ value: fact.id, label: fact.label })) ?? []
    );
  }

  /**
   * 更新依据前由用户明确选择，并清除需要重选的数值字段身份。
   */
  function useCurrentRevision() {
    form.setFieldValue('documentRevisionId', doc?.revisionId);
    form.setFieldValue('countRule', undefined);
    form.setFieldValue('metricRule', undefined);
    form.setFieldValue('expectedMetric', undefined);
    draft.change(true);
    setError(undefined);
  }

  const missing = current ? reviewNeeds(current.content) : [];
  const needsReview = current && current.test.state !== 'REVIEWED' && reviewing;

  return (
    <section className="panel knowledge-document" aria-label="标准题详情">
      <header className="knowledge-heading">
        <div className="knowledge-heading-main">
          <h2 id="knowledge-test-heading" ref={heading} tabIndex={-1}>
            {current?.test.question ?? '新增标准题'}
          </h2>
          <small className="knowledge-source-name">{sourceName}</small>
          {current && (
            <Tag color={current.test.state === 'REVIEWED' ? 'success' : undefined}>
              {testStates[current.test.state]}
            </Tag>
          )}
        </div>
        {historyLink && docId === preferredDocument ? (
          <div className="knowledge-test-context">
            {/* 来源修订和已保存的题目依据分别定位，不能用当前确认修订替代缺失的原依据。 */}
            <span>关联文档</span>
            {historyLink}
            {current?.content.documentRevisionId && (
              <Link
                to={
                  '/knowledge/' +
                  current.test.documentId +
                  '?' +
                  queryString({ source, revisionId: current.content.documentRevisionId })
                }
              >
                查看本题依据
              </Link>
            )}
          </div>
        ) : (
          current &&
          doc && (
            <div className="knowledge-test-context">
              {/* 普通题单和发布任务沿用原有的文档查看入口。 */}
              <span>关联文档</span>
              {allowed(session, 'knowledge.view') ? (
                <Link to={'/knowledge/' + doc.id + '?' + queryString({ source })}>{doc.title}</Link>
              ) : (
                <span>{doc.title}</span>
              )}
            </div>
          )
        )}
      </header>
      <Form
        form={form}
        layout="vertical"
        className="knowledge-content knowledge-edit"
        disabled={save.isPending}
        scrollToFirstError={{ focus: true }}
        onValuesChange={(_, values) => {
          draft.change(testDraftKey(values) !== testDraftKey(initial));
          setError(undefined);
        }}
        initialValues={initial}
        onFinish={(values) => save.mutate({ action: 'save', values })}
        onFinishFailed={({ errorFields }) => {
          // 按首个错误所在页签定位，期望去重数在预期与判定页修正。
          const field = errorFields[0]?.name;
          setStep(field?.[0] === 'expectedCount' ? 'expected' : 'scope');
          if (field) requestAnimationFrame(() => form.scrollToField(field, { focus: true }));
        }}
      >
        <Form.Item name="documentRevisionId" hidden>
          <Input />
        </Form.Item>
        {outdated && (
          <Alert
            type="warning"
            title="关联文档已有新的确认修订"
            action={editing && <Button onClick={useCurrentRevision}>重新绑定依据</Button>}
          />
        )}
        {error && (
          <div id="knowledge-test-error" tabIndex={-1}>
            <Alert type="error" title={readErrorMessage(error)} />
          </div>
        )}
        {/* 两个页签都保留已注册表单，切换时不清除任何输入。 */}
        <Tabs
          className="knowledge-test-tabs"
          activeKey={step}
          onChange={setStep}
          items={[
            {
              key: 'scope',
              label: '问题与范围',
              forceRender: true,
              children: (
                <>
                  {/* 已绑定文档由页头提供，新建时才能选择。 */}
                  <Form.Item
                    name="documentId"
                    hidden={Boolean(current)}
                    label="关联文档"
                    rules={[{ required: true, message: '请选择已确认文档' }]}
                  >
                    <Select
                      disabled={Boolean(current) || !editing}
                      onChange={() => {
                        // 新文档的字段身份和独立样例必须重新选取。
                        form.setFieldValue('countRule', undefined);
                        form.setFieldValue('metricRule', undefined);
                        form.setFieldValue('expectedMetric', undefined);
                      }}
                      options={documents.map((item) => ({ value: item.id, label: item.title }))}
                    />
                  </Form.Item>
                  <Form.Item
                    name="question"
                    label="题目"
                    rules={[{ required: true, whitespace: true, message: '请填写题目' }]}
                  >
                    <Input.TextArea
                      maxLength={300}
                      autoSize={{ minRows: 1, maxRows: 3 }}
                      disabled={!editing}
                    />
                  </Form.Item>
                  <div className="knowledge-test-options">
                    <Form.Item name="coverage" label="覆盖类型">
                      <Select
                        disabled={!editing}
                        options={[
                          { value: 'CAPABILITY', label: '关键能力' },
                          { value: 'BOUNDARY', label: '使用边界' },
                        ]}
                      />
                    </Form.Item>
                    <Form.Item name="mode" label="判定方式">
                      <Select
                        disabled={!editing}
                        options={[
                          { value: 'NUMERIC', label: '去重计数（自动）' },
                          { value: 'METRIC', label: '业务指标（自动）' },
                          { value: 'EXPLANATION', label: '按依据人工裁定' },
                        ]}
                      />
                    </Form.Item>
                  </div>
                </>
              ),
            },
            {
              key: 'expected',
              label: '预期与判定',
              forceRender: true,
              children: (
                <>
                  <div className="knowledge-test-judgment">
                    <section aria-label="判定条件">
                      {mode === 'METRIC' ? (
                        <MetricTestFields
                          metrics={options('METRIC')}
                          columns={options('COLUMN')}
                          disabled={!editing}
                        />
                      ) : mode === 'NUMERIC' ? (
                        <>
                          <IntegerField
                            name="expectedCount"
                            label="期望去重数"
                            min={0}
                            disabled={!editing}
                          />
                          {/* 指标与关联共同决定计数口径，筛选字段和取值并排核对。 */}
                          <div className="knowledge-test-options">
                            <Form.Item name={['countRule', 'metricId']} label="去重指标">
                              <Select options={options('METRIC')} disabled={!editing} />
                            </Form.Item>
                            <Form.Item name={['countRule', 'relationId']} label="使用关联">
                              <Select options={options('RELATION')} disabled={!editing} />
                            </Form.Item>
                          </div>
                          <div className="knowledge-test-options">
                            <Form.Item name={['countRule', 'categoryId']} label="筛选字段">
                              <Select options={options('COLUMN')} disabled={!editing} />
                            </Form.Item>
                            <Form.Item name={['countRule', 'categoryValue']} label="筛选值">
                              <Input maxLength={80} disabled={!editing} />
                            </Form.Item>
                          </div>
                        </>
                      ) : (
                        <>
                          {/* 负例的期望类型必须明确选择，人工判定要点不发送给问数流程。 */}
                          <Form.Item name="expectedAction" label="预期问数动作">
                            <Select
                              disabled={!editing}
                              placeholder="返回知识说明"
                              options={[
                                { value: 'KNOWLEDGE_DELIVERED', label: '返回知识说明' },
                                { value: 'KNOWLEDGE_INSUFFICIENT', label: '缺少知识依据' },
                                { value: 'WAITING', label: '追问澄清' },
                                { value: 'PERMISSION_DENIED', label: '拒绝越权请求' },
                                { value: 'OUT_OF_SCOPE', label: '超出范围' },
                              ]}
                            />
                          </Form.Item>
                          <Form.Item name="expectedExplanation" label="判定要点">
                            <Input.TextArea rows={3} maxLength={3000} disabled={!editing} />
                          </Form.Item>
                        </>
                      )}
                    </section>
                    <section aria-label="判定依据" className="knowledge-test-evidence">
                      <Form.Item name="evidence" label="数据与判定依据">
                        <Input.TextArea rows={6} maxLength={1000} disabled={!editing} />
                      </Form.Item>{' '}
                    </section>
                  </div>
                </>
              ),
            },
          ]}
        />
        {basis.error && <Alert type="warning" title={readErrorMessage(basis.error)} />}
        <footer className="knowledge-actions">
          {needsReview && (draft.changed || missing.length > 0 || outdated) && (
            <span id="knowledge-review-reason" className="knowledge-action-note">
              {draft.changed
                ? '保存草稿后审核'
                : outdated
                  ? '重新核对文档依据后审核'
                  : '审核前需补齐' + missing.join('、')}
            </span>
          )}
          <Space wrap>
            {editing && (
              <Button
                htmlType="submit"
                type={
                  needsReview && !draft.changed && !missing.length && !outdated
                    ? 'default'
                    : 'primary'
                }
                disabled={!doc || !draft.changed}
                loading={save.isPending}
              >
                保存草稿
              </Button>
            )}
            {needsReview && (
              <Button
                type={!draft.changed && !missing.length && !outdated ? 'primary' : 'default'}
                disabled={draft.changed || missing.length > 0 || outdated}
                loading={save.isPending}
                aria-describedby={
                  draft.changed || missing.length > 0 || outdated
                    ? 'knowledge-review-reason'
                    : undefined
                }
                onClick={() => save.mutate({ action: 'review' })}
              >
                审核当前题目
              </Button>
            )}
          </Space>
        </footer>
      </Form>
    </section>
  );
}

/** 当前审核状态在列表与编辑区表达一致。 */
const testStates = { DRAFT: '草稿', REVIEWED: '已审核', REVIEW: '待复核' };

// 地址回显和筛选选项沿用列表相同的状态编码与名称。
const testStateOptions = (Object.keys(testStates) as TestRow['state'][]).map((value) => ({
  value,
  label: testStates[value],
}));

/**
 * 审核操作使用已保存内容，缺项关联到当前按钮。
 */
function reviewNeeds(content: Omit<TestInput, 'documentId'>) {
  const missing: string[] = [];
  if (!content.evidence?.trim()) missing.push('数据与判定依据');
  if (content.mode === 'EXPLANATION') {
    if (!content.expectedExplanation?.trim()) missing.push('判定要点');
  } else if (content.mode === 'METRIC') {
    missing.push(...metricNeeds(content.metricRule, content.expectedMetric));
  } else {
    if (content.expectedCount == null) missing.push('期望去重数');
    const rule = content.countRule;
    if (!rule?.metricId || !rule.relationId || !rule.categoryId || !rule.categoryValue?.trim())
      missing.push('去重指标、关联及筛选条件');
  }
  return missing;
}

/**
 * 表单按当前判定方式比较，切换后保留输入但只保存有效条件。
 */
function testDraftKey(input: Partial<TestInput>) {
  const rule = input.countRule;
  return JSON.stringify([
    input.documentId,
    input.documentRevisionId,
    input.question ?? '',
    input.mode,
    input.coverage,
    input.evidence ?? '',
    input.mode === 'NUMERIC'
      ? [
          input.expectedCount ?? null,
          rule?.metricId,
          rule?.relationId,
          rule?.categoryId,
          rule?.categoryValue,
        ]
      : input.mode === 'METRIC'
        ? [input.metricRule, metricExpected(input.metricRule, input.expectedMetric)]
        : [input.expectedExplanation ?? '', input.expectedAction ?? 'KNOWLEDGE_DELIVERED'],
  ]);
}
