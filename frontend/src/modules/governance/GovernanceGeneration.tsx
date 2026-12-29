import { Alert, Button, Checkbox, Modal, Space, Spin } from 'antd';
import {
  DatabaseOutlined,
  FieldStringOutlined,
  FileTextOutlined,
  TableOutlined,
} from '@ant-design/icons';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { useAppFeedback } from '../../shared/controlAccessibility';
import { api, ApiError, mutation } from '../../shared/api';
import { useReturnFocus } from '../../shared/useReturnFocus';
import { modelFailureLabels } from '../models/types';
import { playGovernanceCue } from './governanceMotion';
import {
  sameGovernanceTarget,
  type Definition,
  type GovernanceObject,
  type Item,
  type Suggestion,
  type Target,
} from './types';
import { useGenerationTask } from './useGenerationTask';

/**
 * 生成前给出当次可见的实际资料修订。
 */
export type GenerationPreview = {
  /** 已由服务端核对的条目及其内容范围。 */
  targets: {
    /** 本次生成对应的治理对象。 */
    target: Target;
    /** 关联或指标发现任务的类别。 */
    discoveryKind: string | null;
    /** 需要生成或更新的定义字段。 */
    contentPaths: string[];
  }[];
  /**
   * 只在有原文查看权时带可识别的资料元数据。
   */
  notes?:
    | {
        /** 作为依据的业务资料标题。 */
        title: string;
        /** 生成时实际读取的资料修订。 */
        revision: number;
        /** 用于回看原资料的编号。 */
        noteId: string;
      }[]
    | null;
  /**
   * 固定当次实际输入、结构和目标的核对凭据。
   */
  reviewToken: string;
};

/**
 * 从实际打开的定义构造生成前置条件，单项和批量使用同一约束。
 */
export function generationTarget(item: Item) {
  return {
    kind: item.target.kind,
    targetId: item.target.targetId,
    precondition: {
      expectedVersion: item.version,
      expectedStructureRevisionId:
        item.structureBasis.columnRevisionId ?? item.structureBasis.objectRevisionId,
    },
  };
}

/**
 * 保留源、表、列的层级，单字段任务明确落到最后一列，批次始终以表为边界。
 */
export function GenerationLocation({
  object,
  column,
}: {
  /** 由当前详情读到的目录标识，不能用业务草稿替换。 */
  object: Pick<GovernanceObject, 'sourceName' | 'qualifiedName'>;
  /** 只有单个字段的预览和建议对比才有明确列名。 */
  column?: string;
}) {
  return (
    <ol className="gov-generation-location" aria-label="治理对象">
      {/* 技术标识允许完整换行，保留可读的层级名称。 */}
      <li>
        <DatabaseOutlined aria-hidden />
        <span>数据源</span>
        {object.sourceName}
      </li>
      <li>
        <TableOutlined aria-hidden />
        <span>表</span>
        {object.qualifiedName}
      </li>
      {column && (
        <li>
          <FieldStringOutlined aria-hidden />
          <span>字段</span>
          {column}
        </li>
      )}
    </ol>
  );
}

/**
 * 生成核对区共用固定资料清单，保留真实标题和修订。
 */
export function GenerationNotes({
  notes,
}: {
  /** 该次生成引用的业务资料及修订。 */
  notes: GenerationPreview['notes'];
}) {
  if (!notes) return null;
  return (
    <section className="gov-generation" aria-label="本次取用的业务说明">
      <h3>
        业务说明 <small>{notes.length} 份</small>
      </h3>
      {notes.length ? (
        <ul className="gov-generation-notes" tabIndex={0}>
          {notes.map((note) => (
            <li key={note.noteId}>
              <span>
                <FileTextOutlined aria-hidden />
                {note.title}
              </span>
              <small>第 {note.revision} 版</small>
            </li>
          ))}
        </ul>
      ) : (
        <p className="gov-empty">当前没有可取用的业务说明</p>
      )}
    </section>
  );
}

/**
 * 提交真实任务、回读实际状态，最后按差异保留人工输入。
 */
export function GovernanceGeneration({
  object,
  source,
  path,
  item,
  fields,
  current,
  apply,
  close,
  initialRequest,
}: {
  /** 从当前表详情继承位置，跨字段切换时同步更新。 */
  object: Pick<GovernanceObject, 'sourceName' | 'qualifiedName'>;
  /** 当前生成任务的数据源。 */
  source: string;
  /** 读取目标及提交建议的接口路径。 */
  path: string;
  /** 生成前的治理对象。 */
  item: Item;
  /** 允许逐项选择的定义字段。 */
  fields: {
    /** 对应治理定义中的内容字段。 */
    key: keyof Definition;
    /** 核对和采纳时显示的字段名。 */
    label: string;
  }[];
  /** 对照建议时保留的当前编辑值。 */
  current: Definition;
  /** 仅将选中的建议内容写回草稿。 */
  apply: (suggestion: Suggestion, paths: (keyof Definition)[]) => void;
  /** 退出建议对照并保留原表单。 */
  close: () => void;
  /** 回看已有生成任务时沿用的请求。 */
  initialRequest?: string;
}) {
  useReturnFocus();
  const { message } = useAppFeedback();
  const [command] = useState(() => crypto.randomUUID());
  const [request, setRequest] = useState(initialRequest);
  const [selected, setSelected] = useState<(keyof Definition)[]>();
  const [opened, setOpened] = useState(false);
  const comparison = useRef<HTMLDivElement>(null);
  const shown = useRef<string | undefined>(undefined);
  const base = path.split('/items/')[0];
  const subject = item.target.kind === 'COLUMN' ? '字段解释' : '表说明';
  const scope = { targets: [generationTarget(item)] };
  const preview = useQuery({
    queryKey: [
      'governance-ai-preview',
      path,
      item.version,
      item.structureBasis.objectRevisionId,
      item.structureBasis.columnRevisionId,
    ],
    queryFn: () =>
      api<GenerationPreview>(base + '/generation-preview', { method: 'POST', body: scope }),
    enabled: request === undefined,
    staleTime: Infinity,
    gcTime: 0,
    retry: false,
  });
  const launch = useMutation({
    mutationFn: () =>
      mutation(
        base + '/generations',
        'POST',
        { ...scope, reviewToken: preview.data?.reviewToken },
        'governance.suggest',
        command,
      ),
    onSuccess: (task) => {
      // 回包不明时公共命令读取仍能恢复稳定任务编号。
      setRequest(task.requestId ?? task.targetId);
    },
    onError: async (error) => {
      // 过期的凭据由重新核对刷新，用户仍需明确提交。
      void message.error(error.message);
      if (error instanceof ApiError && error.code === 409002) {
        await preview.refetch();
      }
    },
  });
  const task = useGenerationTask(source, request);
  const individual = task.data?.targets?.find(
    ({ target, discoveryKind }) => !discoveryKind && sameGovernanceTarget(target, item.target),
  );
  const suggestion = individual?.suggestion;
  // 映射在编辑器中有独立的表单列表，在建议中按整组对比和选择。
  const choices =
    item.target.kind === 'COLUMN'
      ? [...fields, { key: 'valueMappings' as const, label: '编码与含义' }]
      : fields;
  // 同类缺口集中展示，避免多条告警淹没可填入的建议。
  const conflicts = choices.filter(({ key }) => suggestion?.issues?.[key] === 'CONFLICT');
  const missing = choices.filter(({ key }) => suggestion?.issues?.[key] === 'MISSING_EVIDENCE');
  // 已确认和不适用均不可选作新建议，保留本次实际检查范围。
  const retained = choices.filter(({ key }) => suggestion?.issues?.[key] === 'CONFIRMED');
  const skipped = choices.filter(({ key }) => suggestion?.issues?.[key] === 'NOT_APPLICABLE');
  const differences = suggestion
    ? choices.filter(
        ({ key }) =>
          suggestion.content[key] &&
          JSON.stringify(suggestion.content[key]) !== JSON.stringify(current[key]),
      )
    : [];
  // 结构化编码即使原本为空也须主动选择后才会替换整组。
  const checked =
    selected ??
    differences.filter(({ key }) => key !== 'valueMappings' && !current[key]).map(({ key }) => key);
  const failed = (individual?.state ?? task.data?.state) === 'FAILED';
  const withheld = individual?.state === 'SUCCEEDED' && !suggestion;

  useEffect(() => {
    // 等弹窗完成自身焦点交接及实际差异读出，再将核对位置落到正文。
    const entry = comparison.current;
    if (
      !opened ||
      !initialRequest ||
      !entry ||
      !suggestion ||
      shown.current === suggestion.suggestionId
    )
      return;
    shown.current = suggestion.suggestionId;
    playGovernanceCue(entry, 'arrival');
    const active = document.activeElement;
    if (
      active === document.body ||
      (active &&
        entry.closest('[role="dialog"]')?.contains(active) &&
        !active.matches(
          'button:not(.ant-modal-close), input, a[href], textarea, select, [role="checkbox"]',
        ))
    ) {
      // 已主动定位到别的控件时保留用户的阅读位置。
      entry.focus({ preventScroll: true });
    }
  }, [opened, initialRequest, suggestion, differences.length]);

  /**
   * 生成和填入是当前弹窗的连续操作，写入仍通过治理草稿。
   */
  function advance() {
    if (!request) {
      // 预览之后才接收任务。
      launch.mutate();
    } else if (suggestion && item.actions.canEdit && differences.length) {
      // 只应用用户明确选中的内容。
      apply(suggestion, checked);
    } else {
      close();
    }
  }

  return (
    <Modal
      open
      centered
      className="app-dialog gov-ai-dialog"
      width={suggestion ? 900 : 680}
      title={suggestion ? subject + ' · AI 建议对比' : '生成' + subject + '建议'}
      afterOpenChange={setOpened}
      onCancel={close}
      onOk={advance}
      confirmLoading={launch.isPending}
      cancelText="关闭"
      okText={
        !request
          ? '生成建议'
          : suggestion && item.actions.canEdit && differences.length
            ? '填入草稿'
            : '完成'
      }
      okButtonProps={{
        disabled: !request
          ? !preview.data || preview.isFetching || preview.isError
          : Boolean(suggestion && differences.length && item.actions.canEdit && !checked.length) ||
            (!suggestion && !failed && !withheld),
      }}
    >
      {/* 任务进度、失败与建议对比均保留明确的目标。 */}
      <GenerationLocation
        object={object}
        column={item.target.kind === 'COLUMN' ? item.displayName : undefined}
      />
      {/* 预览只展示可见修订和当前范围。 */}
      {!request && (
        <div className="gov-generation">
          {preview.isFetching && (
            <Space role="status">
              <Spin size="small" />
              正在核对可用资料
            </Space>
          )}
          {preview.error && (
            <Alert
              type="error"
              title={preview.error.message}
              action={<Button onClick={() => void preview.refetch()}>重新核对</Button>}
            />
          )}
          <GenerationNotes notes={preview.data?.notes} />
        </div>
      )}
      {/* 只展示已持久化的终态建议，模型错误保留当前输入。 */}
      {request && !suggestion && !failed && !withheld && !task.error && (
        <Space>
          <Spin size="small" />
          正在生成{subject}
        </Space>
      )}
      {withheld && <Alert type="warning" title="当前权限无法查看生成结果" />}
      {task.error && <Alert type="error" title={task.error.message} />}
      {failed && (
        <Alert
          type="error"
          title="生成未完成"
          description={
            modelFailureLabels[individual?.failureCode ?? task.data?.failureCode ?? ''] ??
            '模型服务未返回可用建议。'
          }
        />
      )}
      {suggestion && differences.length > 0 && (
        <Checkbox.Group
          className="gov-ai-choices"
          aria-label="选择填入草稿的内容"
          value={checked}
          onChange={(values) => setSelected(values as (keyof Definition)[])}
        >
          <div
            className="gov-ai-differences"
            role="table"
            aria-label="AI 建议对比"
            tabIndex={initialRequest ? -1 : undefined}
            ref={comparison}
          >
            {/* 列头固定对照方向，长建议由弹窗正文承接滚动。 */}
            <div className="gov-ai-difference gov-ai-difference-head" role="row">
              <span role="columnheader">内容项</span>
              <span role="columnheader">当前内容</span>
              <span role="columnheader">AI 建议</span>
            </div>
            {/* 现有人工文本默认保留，空字段可直接填入候选内容。 */}
            {differences.map(({ key, label }) => (
              <div className="gov-ai-difference" key={key} role="row">
                <div role="rowheader">
                  <Checkbox value={key} disabled={!item.actions.canEdit}>
                    {label}
                  </Checkbox>
                </div>
                <p className="gov-pre-line" role="cell">
                  {renderValue(key, current[key])}
                </p>
                <p className="gov-pre-line gov-ai-proposal" role="cell">
                  {renderValue(key, suggestion.content[key])}
                </p>
              </div>
            ))}
          </div>
        </Checkbox.Group>
      )}
      {/* 只显示明确报告的冲突或缺失项，普通空白不生成待办。 */}
      {conflicts.length > 0 && (
        <Alert
          type="warning"
          showIcon
          title="资料冲突"
          description={conflicts.map(({ label }) => label).join('、')}
        />
      )}
      {missing.length > 0 && (
        <p className="gov-ai-missing">
          <strong>缺少依据</strong>
          {missing.map(({ label }) => label).join('、')}
        </p>
      )}
      {retained.length > 0 && (
        <p className="gov-ai-missing">
          <strong>沿用已确认</strong>
          {retained.map(({ label }) => label).join('、')}
        </p>
      )}
      {skipped.length > 0 && (
        <p className="gov-ai-missing">
          <strong>不适用</strong>
          {skipped.map(({ label }) => label).join('、')}
        </p>
      )}
      {suggestion &&
        !conflicts.length &&
        !missing.length &&
        !retained.length &&
        !skipped.length &&
        !differences.length && <Alert type="info" title="建议与当前内容相同" />}
      {/* 只列获准的实际读数和诊断语句，原始值不出现在任务页面。 */}
      {!!individual?.samples?.length && (
        <details className="gov-dependency-summary">
          <summary>辅助读取 · {individual.samples.length} 轮</summary>
          <ul className="gov-batch-results">
            {individual.samples.map((round) => (
              <li key={round.attempt}>
                <div>
                  第 {round.attempt} 轮 · {round.returnedRows} 行
                  {round.statement && <small className="gov-pre-line">{round.statement}</small>}
                </div>
                <span>
                  {round.status === 'SUCCEEDED'
                    ? '已读取'
                    : round.status === 'FAILED'
                      ? '读取失败'
                      : '未交付'}
                </span>
              </li>
            ))}
          </ul>
        </details>
      )}
    </Modal>
  );
}

/**
 * 不转换编码，保留前导零及同一编码的已记录别名。
 */
function renderValue(key: keyof Definition, value: Definition[keyof Definition]) {
  if (Array.isArray(value)) {
    return (
      value
        .map(({ code, meaning, queryAliases }) =>
          [code, meaning, queryAliases].filter(Boolean).join(' · '),
        )
        .join('\n') || '—'
    );
  }
  if (key === 'unitRequirement' && value) return value === 'REQUIRED' ? '必填' : '选填';
  return value || '—';
}
