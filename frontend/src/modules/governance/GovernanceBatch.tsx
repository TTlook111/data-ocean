import {
  Alert,
  Button,
  Checkbox,
  Input,
  Modal,
  Pagination,
  Progress,
  Space,
  Spin,
  Tag,
} from 'antd';
import { SearchOutlined } from '@ant-design/icons';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { api, ApiError, mutation, queryString } from '../../shared/api';
import { useReturnFocus } from '../../shared/useReturnFocus';
import type { Page } from '../../shared/contracts';
import { modelFailureLabels } from '../models/types';
import {
  GenerationLocation,
  GenerationNotes,
  generationTarget,
  type GenerationPreview,
} from './GovernanceGeneration';
import { playGovernanceCue } from './governanceMotion';
import type { ColumnRow, GenerationTarget, GovernanceObject, Item } from './types';
import { useGenerationTask } from './useGenerationTask';

/**
 * 批量生成保留业务条目名称及任务编号，关闭后仍可回看。
 */
export type BatchRun = {
  /**
   * 实际接收的批次编号。
   */
  request: string;
  /**
   * 生成范围内选定字段的技术名称。
   */
  fields: Record<string, string>;
};

/**
 * 批量发现与单独页签使用相同的候选类型。
 */
const discoveryNames = { RELATION: '发现关联候选', METRIC: '发现指标候选' };

/**
 * 每个批内目标只显示实际执行状态。
 */
const states: Record<
  string,
  {
    /** 任务状态的显示名称。 */
    label: string;
    /** 区分处理阶段的状态颜色。 */
    color?: string;
  }
> = {
  PENDING_DISPATCH: { label: '等待派发' },
  QUEUED: { label: '已排队' },
  RUNNING: { label: '生成中', color: 'processing' },
  SUCCEEDED: { label: '已完成', color: 'success' },
  FAILED: { label: '未完成', color: 'error' },
};

/**
 * 在同一弹窗选择真实范围、核对资料并回看每项独立结果。
 */
export function GovernanceBatch({
  source,
  object,
  base,
  run,
  accepted,
  onView,
  close,
}: {
  /** 发起批量治理的数据源。 */
  source: string;
  /** 来源、表名和生成目标取自同一份目录详情。 */
  object: GovernanceObject;
  /** 当前来源的治理接口前缀。 */
  base: string;
  /** 继续查看的既有批量任务。 */
  run?: BatchRun;
  /** 受理后将实际任务交回页面。 */
  accepted: (run?: BatchRun) => void;
  /** 打开某个生成目标的结果。 */
  onView: (result: GenerationTarget) => void;
  /** 退出批量生成窗口。 */
  close: () => void;
}) {
  useReturnFocus();
  const table = object.tableEntry;
  const [keyword, setKeyword] = useState('');
  const [pageNum, setPageNum] = useState(1);
  const [fields, setFields] = useState<
    {
      /** 已选字段的稳定标识。 */
      value: string;
      /** 字段的业务显示名称。 */
      label: string;
    }[]
  >([]);
  const [selected, setSelected] = useState<string[]>([]);
  const [reviewing, setReviewing] = useState(false);
  const selectionSummary = useRef<HTMLDivElement>(null);
  const results = useRef<HTMLUListElement>(null);
  const launchedHere = useRef<string | undefined>(undefined);
  const [command, setCommand] = useState(() => crypto.randomUUID());
  const tableSelected = selected.includes('TABLE');
  const discoveryKinds = selected.filter((value) => value !== 'TABLE');
  const count = Number(tableSelected) + fields.length + discoveryKinds.length;
  // 表说明和字段共享十个定义名额，发现任务独立计入批次。
  const maxFields = 10 - Number(tableSelected);
  const columns = useQuery({
    queryKey: ['governance', base, 'batch-fields', keyword, pageNum],
    enabled: !reviewing && !run,
    queryFn: () =>
      api<Page<ColumnRow>>(base + '/columns?' + queryString({ keyword, pageNum, pageSize: 10 })),
  });
  // 按原有十项上限从服务端待处理队列补入一批，保留人工选择。
  const pending = useMutation({
    mutationFn: () =>
      api<Page<ColumnRow>>(base + '/columns?' + queryString({ status: 'PENDING', pageSize: 20 })),
    onSuccess: ({ items }) =>
      setFields((current) =>
        [
          ...current,
          ...items
            .filter((row) => !current.some((field) => field.value === row.target.targetId))
            .map((row) => ({ value: row.target.targetId, label: row.name })),
        ].slice(0, maxFields),
      ),
  });
  const preview = useQuery({
    queryKey: ['governance', base, 'batch-preview', command],
    enabled: reviewing && !run,
    staleTime: Infinity,
    gcTime: 0,
    retry: false,
    queryFn: async () => {
      // 刚核对的条目版本与最终预览凭据作为一个请求范围使用。
      const items = await Promise.all([
        ...(tableSelected ? [api<Item>(base + '/items/TABLE/' + table.target.objectId)] : []),
        ...fields.map((field) => api<Item>(base + '/items/COLUMN/' + field.value)),
      ]);
      const scope = { targets: items.map(generationTarget), discoveryKinds };
      const result = await api<GenerationPreview>(base + '/generation-preview', {
        method: 'POST',
        body: scope,
      });
      return { scope, result };
    },
  });
  const launch = useMutation({
    mutationFn: () =>
      mutation(
        base + '/generations',
        'POST',
        { ...preview.data?.scope, reviewToken: preview.data?.result.reviewToken },
        'governance.suggest',
        command,
      ),
    onSuccess: (result) => {
      // 请求答复丢失时依旧使用公共命令查询恢复同一批次。
      const request = result.requestId ?? result.targetId;
      if (request) {
        launchedHere.current = request;
        accepted({
          request,
          fields: Object.fromEntries(fields.map(({ value, label }) => [value, label])),
        });
      }
    },
  });
  const task = useGenerationTask(source, run?.request);
  // 核对依据到期后先重读，避免相同失效凭据被连续提交。
  const expired = launch.error instanceof ApiError && launch.error.code === 409002;
  const targets = task.data?.targets ?? [];
  const done = targets.filter(({ state }) => state === 'SUCCEEDED' || state === 'FAILED').length;
  const failed = targets.filter(({ state }) => state === 'FAILED').length;
  const complete = targets.length > 0 && done === targets.length;

  useEffect(() => {
    // 切换到核对阶段时，把键盘阅读位置放在实际选中条目上。
    if (reviewing && !run) selectionSummary.current?.focus({ preventScroll: true });
  }, [reviewing, run]);

  useEffect(() => {
    // 仅本次实际提交的批次全部结束后强调首个可核对入口，回看旧任务不播放。
    if (!run || launchedHere.current !== run.request || !complete || task.isError) return;
    launchedHere.current = undefined;
    const first = results.current?.querySelector<HTMLElement>('[data-reviewable] button');
    if (first) playGovernanceCue(first, 'highlight');
  }, [complete, run, task.isError]);

  /**
   * 修改范围会生成新的幂等命令，重复提交相同范围仍使用原编号。
   */
  function edit() {
    setReviewing(false);
    setCommand(crypto.randomUUID());
    launch.reset();
  }

  return (
    <Modal
      open
      centered
      className="app-dialog gov-ai-dialog"
      title={run ? '批量生成结果' : reviewing ? '核对生成范围' : '批量生成 AI 建议'}
      width={680}
      onCancel={close}
      footer={
        /* 页脚操作与当前阶段一致，关闭任务不会改写现有业务定义。 */
        run ? (
          <Space>
            {complete && (
              <Button
                onClick={() => {
                  accepted(undefined);
                  edit();
                }}
              >
                新建批次
              </Button>
            )}
            <Button type="primary" onClick={close}>
              完成
            </Button>
          </Space>
        ) : (
          <div className="gov-batch-footer">
            <span role="status">
              已选 <strong>{count}</strong> 项
            </span>
            <Button disabled={launch.isPending} onClick={reviewing ? edit : close}>
              {reviewing ? '返回选择' : '取消'}
            </Button>
            <Button
              type="primary"
              loading={preview.isFetching || launch.isPending}
              disabled={
                reviewing
                  ? preview.isFetching || (!preview.data && !preview.isError)
                  : pending.isPending || count === 0 || fields.length > maxFields
              }
              onClick={() => {
                // 先核对范围，实际提交仍由用户在下一步触发。
                if (!reviewing) {
                  // 提交前展示本批选定的具体条目。
                  setReviewing(true);
                } else if (expired || preview.isError) {
                  // 重新核对不启动模型，保留当前选择并等用户再次确认。
                  launch.reset();
                  setCommand(crypto.randomUUID());
                } else {
                  // 同一有效预览的重复提交沿用原命令。
                  launch.mutate();
                }
              }}
            >
              {!reviewing ? '核对范围' : expired || preview.isError ? '重新核对' : '生成建议'}
            </Button>
          </div>
        )
      }
    >
      {/* 当前表贯穿选择、核对与结果，不随字段筛选而改变。 */}
      <GenerationLocation object={object} />
      <div className="gov-generation">
        {!reviewing && !run && (
          <>
            {/* 仅处理当前表时无需选择任何字段。 */}
            <section className="gov-generation">
              <h3>表级任务</h3>
              <Checkbox.Group
                className="gov-table-tasks"
                aria-label="表级任务"
                value={selected}
                onChange={setSelected}
                disabled={pending.isPending}
              >
                <Checkbox
                  aria-label="生成表说明"
                  value="TABLE"
                  disabled={pending.isPending || fields.length === 10}
                >
                  生成表说明
                </Checkbox>
                {Object.entries(discoveryNames).map(([value, label]) => (
                  <Checkbox key={value} value={value} aria-label={label}>
                    {label}
                  </Checkbox>
                ))}
              </Checkbox.Group>
            </section>
            {/* 逐列选择字段解释。翻页及搜索仅改变可见范围，保留之前选中的列。 */}
            <section className="gov-generation" aria-label="字段解释">
              <div className="gov-field-heading">
                <h3>
                  字段解释
                  {fields.length > 0 && (
                    <small>
                      已选 {fields.length} 个{fields.length >= maxFields && ' · 本批已达上限'}
                    </small>
                  )}
                </h3>
                {fields.length > 0 && (
                  <Button
                    type="link"
                    size="small"
                    disabled={pending.isPending}
                    onClick={() => setFields([])}
                  >
                    清空字段
                  </Button>
                )}
                <Button
                  type="link"
                  size="small"
                  onClick={() => pending.mutate()}
                  loading={pending.isPending}
                  disabled={fields.length >= maxFields}
                >
                  选取待处理字段
                </Button>
              </div>
              {pending.data?.items.length === 0 && <span role="status">暂无待处理字段</span>}
              {pending.error && <Alert type="error" title={pending.error.message} />}
              <div className="gov-field-picker">
                <Input
                  variant="borderless"
                  aria-label="搜索当前表字段"
                  placeholder="搜索当前表字段"
                  prefix={<SearchOutlined aria-hidden />}
                  allowClear
                  value={keyword}
                  onChange={(event) => {
                    // 过滤后的字段分页从头开始，避免落入空页。
                    setKeyword(event.target.value);
                    setPageNum(1);
                  }}
                />
                {columns.isPending && <Spin size="small" />}
                {columns.error && (
                  <Alert
                    type="error"
                    title={columns.error.message}
                    action={
                      <Button size="small" onClick={() => void columns.refetch()}>
                        重新读取
                      </Button>
                    }
                  />
                )}
                {columns.data?.items.length === 0 && (
                  <p className="gov-empty" role="status">
                    {keyword ? '没有匹配的字段' : '当前表没有可选字段'}
                  </p>
                )}
                {columns.data && columns.data.items.length > 0 && (
                  <div className="gov-field-options">
                    {columns.data.items.map((row) => {
                      // 使用目录编号识别已选项，字段名和原生类型仅用于显示。
                      const id = row.target.targetId;
                      const checked = fields.some((field) => field.value === id);
                      return (
                        <Checkbox
                          key={id}
                          checked={checked}
                          aria-label={row.name}
                          disabled={pending.isPending || (!checked && fields.length >= maxFields)}
                          onChange={(event) => {
                            // 保留其他页的选择和已选顺序。
                            setFields(
                              event.target.checked
                                ? [...fields, { value: id, label: row.name }]
                                : fields.filter((field) => field.value !== id),
                            );
                          }}
                        >
                          <span>{row.name}</span>
                          <small>{row.nativeType}</small>
                        </Checkbox>
                      );
                    })}
                  </div>
                )}
                {columns.data && columns.data.total > columns.data.pageSize && (
                  <Pagination
                    size="small"
                    showSizeChanger={false}
                    current={columns.data.pageNum}
                    pageSize={columns.data.pageSize}
                    total={columns.data.total}
                    onChange={setPageNum}
                  />
                )}
              </div>
            </section>
          </>
        )}
        {reviewing && !run && (
          <>
            {/* 核对时把表任务和字段清单分开，避免把物理列名误认为表说明内容。 */}
            <div
              ref={selectionSummary}
              tabIndex={-1}
              className="gov-batch-targets"
              aria-label="选定条目"
            >
              {selected.length > 0 && (
                <div>
                  <h3>表级任务</h3>
                  <p>
                    {[
                      ...(tableSelected ? ['生成表说明'] : []),
                      ...Object.entries(discoveryNames)
                        .filter(([kind]) => discoveryKinds.includes(kind))
                        .map(([, label]) => label),
                    ].join('、')}
                  </p>
                </div>
              )}
              {fields.length > 0 && (
                <div>
                  <h3>
                    字段解释 <small>{fields.length} 个</small>
                  </h3>
                  <ul aria-label="选定字段">
                    {fields.map((field) => (
                      <li key={field.value}>{field.label}</li>
                    ))}
                  </ul>
                </div>
              )}
            </div>
            <GenerationNotes notes={preview.data?.result.notes} />
            {(preview.error || launch.error) && (
              <Alert type="error" title={(preview.error ?? launch.error)?.message} />
            )}
          </>
        )}
        {run && (
          <p role="status">
            {targets.length ? done + ' / ' + targets.length + ' 项已结束' : '正在读取'}
            {failed > 0 && <small className="gov-batch-failures"> · {failed} 项生成未完成</small>}
          </p>
        )}
        {run && (
          <>
            {/* 每项独立回看，成功建议仍需进入原编辑器选择差异。 */}
            <div className="gov-batch-progress">
              {/* 等待目标时不显示预计百分比，到达任一真实终态才计入进度。 */}
              {targets.length > 0 && !task.isError ? (
                <Progress
                  aria-label="批量生成进度"
                  percent={Math.floor((done / targets.length) * 100)}
                  showInfo={false}
                  status="normal"
                />
              ) : (
                task.isPending && <Spin size="small" />
              )}
            </div>
            {task.error && (
              <Alert
                type="error"
                title={task.error.message}
                action={
                  <Button size="small" onClick={() => void task.refetch()}>
                    重新读取
                  </Button>
                }
              />
            )}
            <ul
              className="gov-batch-results gov-batch-result-list"
              aria-label="批量生成条目"
              ref={results}
            >
              {targets.map((result) => {
                // 名称固定来自选择范围，发现结果用所属候选类型识别。
                const status = states[result.state];
                const reviewable =
                  result.state === 'SUCCEEDED' &&
                  Boolean(result.suggestion || result.discoveryKind);
                const name = result.discoveryKind
                  ? discoveryNames[result.discoveryKind]
                  : result.target.kind === 'TABLE'
                    ? '表说明'
                    : (run.fields[result.target.targetId] ?? result.target.targetId);
                return (
                  <li key={result.requestId} data-reviewable={reviewable || undefined}>
                    <div>
                      <strong>{name}</strong>
                      {result.failureCode && (
                        <small>
                          {modelFailureLabels[result.failureCode] ?? '模型未返回可用结果'}
                        </small>
                      )}
                    </div>
                    <Tag color={status?.color}>{status?.label ?? result.state}</Tag>
                    {/* 为查看入口预留空间，状态变化不挤动名称和标签。 */}
                    <span className="gov-batch-review-action">
                      {reviewable && (
                        <Button type="link" onClick={() => onView(result)}>
                          {result.discoveryKind ? '查看候选' : '查看建议'}
                        </Button>
                      )}
                    </span>
                  </li>
                );
              })}
            </ul>
          </>
        )}
      </div>
    </Modal>
  );
}
