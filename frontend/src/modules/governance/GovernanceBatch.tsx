import { Alert, Button, Checkbox, Modal, Progress, Select, Space, Spin, Tag } from 'antd';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { selectSearchIcon } from '../../shared/controlAccessibility';
import { api, mutation, queryString } from '../../shared/api';
import { useReturnFocus } from '../../shared/useReturnFocus';
import type { Page } from '../../shared/contracts';
import { modelFailureLabels } from '../models/types';
import { GenerationNotes, generationTarget, type GenerationPreview } from './GovernanceGeneration';
import { playGovernanceCue } from './governanceMotion';
import type { ColumnRow, GenerationTarget, Item } from './types';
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
  sourceName,
  base,
  table,
  run,
  accepted,
  onView,
  close,
}: {
  /** 发起批量治理的数据源。 */
  source: string;
  /** 核对时显示的来源名称。 */
  sourceName: string;
  /** 当前来源的治理接口前缀。 */
  base: string;
  /** 本批字段所属的表定义。 */
  table: Item;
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
  const [keyword, setKeyword] = useState('');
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
  const selectionSummary = useRef<HTMLParagraphElement>(null);
  const results = useRef<HTMLUListElement>(null);
  const launchedHere = useRef<string | undefined>(undefined);
  const [command, setCommand] = useState(() => crypto.randomUUID());
  const tableSelected = selected.includes('TABLE');
  const discoveryKinds = selected.filter((value) => value !== 'TABLE');
  const count = Number(tableSelected) + fields.length + discoveryKinds.length;
  const columns = useQuery({
    queryKey: ['governance', base, 'batch-fields', keyword],
    enabled: !reviewing && !run,
    queryFn: () =>
      api<Page<ColumnRow>>(base + '/columns?' + queryString({ keyword, pageSize: 30 })),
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
        ].slice(0, 10 - Number(tableSelected)),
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
      className="app-dialog"
      title={run ? '批量生成结果' : '批量生成 AI 建议'}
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
          <Space>
            {reviewing && (
              <Button disabled={launch.isPending} onClick={edit}>
                返回选择
              </Button>
            )}
            <Button
              type="primary"
              loading={preview.isFetching || launch.isPending}
              disabled={
                reviewing
                  ? !preview.data
                  : pending.isPending || count === 0 || fields.length + Number(tableSelected) > 10
              }
              onClick={() => {
                // 先核对范围，实际提交仍由用户在下一步触发。
                if (reviewing) launch.mutate();
                else setReviewing(true);
              }}
            >
              {reviewing ? '生成建议' : '核对范围'}
            </Button>
          </Space>
        )
      }
    >
      {/* 固定数据源和范围并列，字号、颜色及间距沿用治理页面。 */}
      <div className="gov-generation">
        <dl className="gov-generation-summary gov-batch-summary">
          <dt>数据源</dt>
          <dd>{sourceName}</dd>
          <dt>生成范围</dt>
          <dd aria-live={run ? 'polite' : undefined}>
            {run
              ? targets.length
                ? done + ' / ' + targets.length + ' 项已结束'
                : '正在读取'
              : (preview.data?.result.targets?.length ?? count) + ' 项'}
            {run && failed > 0 && (
              <small className="gov-batch-failures"> · {failed} 项生成未完成</small>
            )}
          </dd>
        </dl>
        {!reviewing && !run && (
          <div className="gov-batch-selection">
            {/* 表说明和两个发现类型可组合，字段从当前表的成功目录选择。 */}
            <Checkbox.Group aria-label="生成内容" value={selected} onChange={setSelected}>
              <Checkbox value="TABLE" aria-label="表说明" disabled={fields.length === 10}>
                表说明
              </Checkbox>
              {Object.entries(discoveryNames).map(([value, label]) => (
                <Checkbox key={value} value={value} aria-label={label}>
                  {label}
                </Checkbox>
              ))}
            </Checkbox.Group>
            <Space>
              <label htmlFor="gov-batch-fields">字段</label>
              <Button
                size="small"
                onClick={() => pending.mutate()}
                loading={pending.isPending}
                disabled={fields.length + Number(tableSelected) >= 10}
              >
                补入待处理字段
              </Button>
              {pending.data?.items.length === 0 && <span role="status">暂无待处理字段</span>}
            </Space>
            {pending.error && <Alert type="error" title={pending.error.message} />}
            <Select
              id="gov-batch-fields"
              aria-label="搜索并选择字段"
              mode="multiple"
              labelInValue
              allowClear
              maxCount={10 - Number(tableSelected)}
              maxTagCount="responsive"
              placeholder="搜索并选择字段"
              showSearch={{
                searchIcon: selectSearchIcon,
                filterOption: false,
                onSearch: setKeyword,
              }}
              value={fields}
              onChange={setFields}
              loading={columns.isFetching}
              options={columns.data?.items.map((field) => ({
                value: field.target.targetId,
                label: field.name,
              }))}
            />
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
          </div>
        )}
        {reviewing && !run && (
          <>
            {/* 比对固定的真实资料修订，预览错误保留已选范围。 */}
            <p
              ref={selectionSummary}
              tabIndex={-1}
              className="gov-batch-targets"
              aria-label="选定条目"
            >
              {[
                ...(tableSelected ? ['表说明'] : []),
                ...fields.map(({ label }) => label),
                ...Object.entries(discoveryNames).flatMap(([value, label]) =>
                  discoveryKinds.includes(value) ? [label] : [],
                ),
              ].join('、')}
            </p>
            <GenerationNotes notes={preview.data?.result.notes} />
            {(preview.error || launch.error) && (
              <Alert type="error" title={(preview.error ?? launch.error)?.message} />
            )}
          </>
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
