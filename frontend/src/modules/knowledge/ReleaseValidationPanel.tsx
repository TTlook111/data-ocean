import { Alert, App, Button, Form, Input, Modal, Radio, Select, Table, Tag } from 'antd';
import { useState } from 'react';
import { displayTime } from '../../shared/Records';
import { useSession } from '../../shared/session';
import { metricPointText, metricSummary, type MetricValues } from './metricTest';
import { factKindNames, releaseStates, type ReleaseTask } from './types';
import { useReleaseCommand } from './useReleaseCommand';

/**
 * 逐题结果来自当前或指定的历史运行。
 */
export type ValidationDetail = {
  /** 当前选定的验证运行。 */
  run: ValidationRun | null;
  /** 同一候选可回看的验证记录。 */
  history: ValidationRun[];
  /** 是否有权展开逐题结果。 */
  canReadResults: boolean;
  /** 完整文档片段和可能引述原文的裁定依据需要正文查看权。 */
  canReadEvidence: boolean;
  /** 本轮实际运行的标准题验证结果。 */
  questions: ValidationQuestion[];
};

/**
 * 一次执行绑定确切的候选和构建代次。
 */
export type ValidationRun = {
  /** 本次验证运行的唯一编号。 */
  id: string;
  /** 本轮验证使用的冻结候选。 */
  candidateId: string;
  /** 实际检索的索引构建编号。 */
  buildId: string;
  /** 当前验证的执行或裁定状态。 */
  state: ReleaseTask['status'] | 'QUEUED' | 'RUNNING' | 'AGENT_RUNNING' | 'RECOVERY_PASSED';
  /** 本轮验证任务建立时间。 */
  createdAt: string;
};

/**
 * 原始技术结果及该轮实际证据。
 */
export type ValidationQuestion = {
  /** 单题结果编号，供裁定和回看使用。 */
  id: string;
  /** 标准题的稳定编号。 */
  testId: string;
  /** 候选冻结的审核题修订。 */
  testRevisionId: string;
  /** 该标准题修订的显示序号。 */
  revision: number;
  /** 本题适用的独立判定方式。 */
  mode: 'NUMERIC' | 'METRIC' | 'EXPLANATION';
  /** 预计与实测分别来自不可变审核修订及本轮源查询。 */
  expectedMetric?: MetricValues | null;
  /** 业务源实际执行得到的指标值。 */
  actualMetric?: MetricValues | null;
  /** 本轮验证使用的原题干。 */
  question: string;
  /** 审核时保存的独立期望。 */
  expected: string;
  /** 支持期望值的判定依据。 */
  basis: string;
  /** 只读源端实际去重计数。 */
  actualCount: string | null;
  /** 实际问数结果，与固定规则结论独立。 */
  queryState?: 'PENDING' | 'PASSED' | 'FAILED' | null;
  /** 真实交付类型或核对失败原因。 */
  queryOutcome?: string | null;
  /** 题目审核时确定的预期动作。 */
  expectedAction?: string | null;
  /** 本轮验证可回看的执行说明。 */
  statement: string | null;
  /** 未完成验证时的受控故障代码。 */
  failureCode: string | null;
  /** 逐题通过、失败或待裁定状态。 */
  state: keyof typeof results;
  /** 本题实际执行主体编号。 */
  executorId: string;
  /** 本轮检索命中的知识片段及引用。 */
  evidence: {
    /** 片段在候选知识中的顺序。 */
    ordinal: number;
    /** 受正文阅读权限制的命中内容。 */
    body: string;
    /** 用于核对片段一致性的摘要。 */
    digest: string;
    /** 支撑该片段的治理修订集合。 */
    evidence: {
      /** 被引用的业务对象。 */
      objectId: string;
      /** 治理依据类别。 */
      kind: string;
      /** 相应类别下的目标编号。 */
      targetId: string;
      /** 用于本次验证的确切确认修订。 */
      factRevisionId: string;
    }[];
  }[];
  /** 对待裁定结果作出的人工决定。 */
  judgment: {
    /** 本题人工裁定的通过或退回结论。 */
    decision: 'PASSED' | 'FAILED';
    /** 作出该结论的依据。 */
    reason: string | null;
    /** 实际裁定人员。 */
    decidedBy: string;
    /** 完成裁定的时间。 */
    decidedAt: string;
  } | null;
};

/**
 * 正文之外的确认引用按已有治理分类阅读。
 */
function ValidationReferences({
  references,
}: {
  /** 当前知识片段关联的治理证据。 */
  references: ValidationQuestion['evidence'][number]['evidence'];
}) {
  const kinds = [...new Set(references.map((reference) => reference.kind))];
  return (
    <details className="knowledge-validation-references">
      <summary>同版治理引用 · {references.length} 项</summary>
      {/* 类型标题用于定位，回看时仍能核对条目和对应的确认修订。 */}
      {kinds.map((kind) => {
        const group = references.filter((reference) => reference.kind === kind);
        return (
          <section key={kind}>
            <h5>
              {factKindNames[kind] ?? kind} <span>{group.length}</span>
            </h5>
            <ul>
              {group.map((reference) => (
                // 修订身份属于该条来源证据，始终与条目编号同时显示。
                <li key={reference.targetId + ':' + reference.factRevisionId}>
                  <span>{reference.targetId}</span>
                  <small>确认修订 {reference.factRevisionId}</small>
                </li>
              ))}
            </ul>
          </section>
        );
      })}
    </details>
  );
}

/** 两类验证共用稳定动作名称，不展示原始模型响应或受限结果。 */
const outcomes: Record<string, string> = {
  RESULT_DELIVERED: '返回数值',
  KNOWLEDGE_DELIVERED: '返回知识说明',
  KNOWLEDGE_INSUFFICIENT: '缺少知识依据',
  PERMISSION_DENIED: '拒绝越权请求',
  WAITING: '追问澄清',
  OUT_OF_SCOPE: '超出范围',
  INPUT_STALE: '验证条件已变化',
  WRONG_BINDING: '实际版本不符',
  WRONG_METRIC: '实际指标不符',
  PLAN_MISMATCH: '实际查询条件与参考计划不符',
  WRONG_RELATION: '实际关联不符',
  RESULT_MISMATCH: '数值、单位或日期不符',
  UNEXPECTED_SQL: '本题不应执行查询',
  MISSING_EXECUTION: '执行证据不完整',
  TRIAL_MISMATCH: '问数与题目不匹配',
  ACCESS_CHANGED: '执行权限已变化',
  TECHNICAL_FAILURE: '问数执行异常',
  QUERY_SEMANTIC_MISMATCH: '语义复核不一致',
  MODEL_RESULT_UNKNOWN: '模型调用结果待核实',
  QUERY_STEP_FAILED: '问数节点执行失败',
  RESOURCE_EXCEEDED: '超过执行限制',
  USER_CANCELLED: '已取消',
  WAIT_EXPIRED: '等待超时',
};

/**
 * 与原型一致的逐题状态名称。
 */
const results = {
  PASSED: '通过',
  FAILED: '未通过',
  PENDING_JUDGMENT: '待裁定',
  EXECUTION_ERROR: '执行异常',
  CONDITIONS_INVALID: '条件失效',
  PENDING: '待执行',
  CANCELED: '已取消',
} as const;

/**
 * 以有效裁定作为展示状态，保留原技术行为。
 */
function resultState(question: ValidationQuestion) {
  return question.judgment?.decision ?? question.state;
}

/**
 * 单题执行异常可回看明确原因。
 */
const failureLabels: Record<string, string> = {
  NO_EVIDENCE: '未召回候选证据',
  ACCESS_CHANGED: '题目执行人的来源或规则已变化',
  QUERY_BASIS_INVALID: '召回内容或治理定义不能支持本题计数',
  QUERY_FAILED: '未取得只读查询结果',
  INPUT_STALE: '候选依据已变化',
  INDEX_READBACK_MISMATCH: '索引回读与候选不一致',
  INDEX_UNAVAILABLE: '索引暂不可用',
  VALIDATION_TIMEOUT: '本轮验证超时',
  MODEL_AUTH: '向量服务鉴权失败',
  MODEL_FORMAT: '向量服务响应不可用',
  MODEL_QUOTA: '模型服务额度不足，请联系管理员核对。',
  MODEL_RATE_LIMIT: '向量服务暂时限流',
  MODEL_RESULT_UNKNOWN: '向量服务结果待核实',
};

/**
 * 在任务首屏显示本轮四类结果数量。
 */
export function ValidationSummary({
  data,
}: {
  /** 当前验证运行的结果汇总。 */
  data: ValidationDetail;
}) {
  if (!data.run || !data.canReadResults || ['QUEUED', 'RUNNING'].includes(data.run.state)) {
    return null;
  }
  // 固定对账和真实问数都完成后才能计入通过。历史记录保留当次实际覆盖。
  const states = data.questions.map((row) =>
    row.queryState === 'FAILED'
      ? 'FAILED'
      : row.queryState === 'PENDING'
        ? 'PENDING'
        : resultState(row),
  );
  const metrics = [
    { label: '通过', count: states.filter((state) => state === 'PASSED').length, tone: 'success' },
    { label: '未通过', count: states.filter((state) => state === 'FAILED').length, tone: 'error' },
    {
      label: '待裁定',
      count: states.filter((state) => state === 'PENDING_JUDGMENT').length,
      tone: 'warning',
    },
    {
      label: '执行异常',
      count: states.filter((state) => ['CONDITIONS_INVALID', 'EXECUTION_ERROR'].includes(state))
        .length,
      tone: 'error',
    },
  ];
  return (
    <div className="knowledge-validation-summary" aria-label="验证结果汇总">
      {data.run.state === 'AGENT_RUNNING' && <Tag color="processing">问数验证中</Tag>}
      {/* 数量为零时使用中性色，避免误认为存在待办。 */}
      {metrics.map(({ label, count, tone }) => (
        <Tag key={label} color={count ? tone : undefined}>
          {label} {count}
        </Tag>
      ))}
    </div>
  );
}

/**
 * 展示本轮或历史逐题结果，回看不改变当前运行。
 */
export function ValidationReport({
  data,
  title = '候选验证',
  activeRun,
  selected,
  select,
  open,
  canJudge,
}: {
  /** 允许回看的验证报告。 */
  data: ValidationDetail;
  /** 恢复验证沿用报告布局和逐题证据。 */
  title?: string;
  /** 当前仍可办理的验证运行。 */
  activeRun?: string;
  /** 正在回看的历史运行。 */
  selected?: string;
  /** 切换到指定运行的报告。 */
  select: (run?: string) => void;
  /** 打开某道标准题的真实结果。 */
  open: (item: ValidationQuestion, judge: boolean) => void;
  /** 是否可对待裁定项作出决定。 */
  canJudge: boolean;
}) {
  const order = {
    PENDING_JUDGMENT: 0,
    EXECUTION_ERROR: 1,
    CONDITIONS_INVALID: 1,
    FAILED: 1,
    PENDING: 2,
    CANCELED: 2,
    PASSED: 3,
  };
  const list = [...data.questions].sort((a, b) => order[resultState(a)] - order[resultState(b)]);
  const judging = canJudge && data.run?.id === activeRun && data.run?.state !== 'AGENT_RUNNING';
  return (
    <section className="knowledge-build-section" aria-label={title}>
      {/* 原型的独立报告区承载运行切换及逐题结果。 */}
      <header className="knowledge-validation-heading">
        <h2>{title}</h2>
        {data.history.some((run) => run.id !== activeRun) && (
          <Select
            aria-label="验证运行"
            value={selected ?? ''}
            options={[
              { value: '', label: '当前运行' },
              ...data.history
                .filter((run) => run.id !== activeRun)
                .map((run) => ({
                  value: run.id,
                  label:
                    displayTime(run.createdAt) +
                    ' · ' +
                    (run.state === 'QUEUED' ||
                    run.state === 'RUNNING' ||
                    run.state === 'AGENT_RUNNING'
                      ? '验证中'
                      : run.state === 'RECOVERY_PASSED'
                        ? '验证已完成'
                        : releaseStates[run.state]),
                })),
            ]}
            onChange={(run) => select(run || undefined)}
          />
        )}
      </header>
      {data.run ? (
        <>
          <span className="muted">
            {data.run.id} · {displayTime(data.run.createdAt)}
          </span>
          {data.canReadResults ? (
            <Table<ValidationQuestion>
              rowKey="id"
              size="middle"
              pagination={false}
              scroll={{ x: 850 }}
              dataSource={list}
              columns={[
                { title: '标准题', dataIndex: 'question', ellipsis: true },
                {
                  title: '预期',
                  width: 150,
                  ellipsis: true,
                  render: (_, row) =>
                    row.expectedMetric ? metricSummary(row.expectedMetric) : row.expected,
                },
                {
                  title: '实际及依据',
                  width: 172,
                  ellipsis: true,
                  render: (_, row) =>
                    row.actualMetric
                      ? metricSummary(row.actualMetric)
                      : (row.actualCount ??
                        (row.evidence.length
                          ? '已召回 ' + row.evidence.length + ' 段依据'
                          : row.failureCode
                            ? (failureLabels[row.failureCode] ?? '未取得技术结果')
                            : '—')),
                },
                {
                  title: '固定对账',
                  width: 108,
                  render: (_, row) => <Tag>{results[resultState(row)]}</Tag>,
                },
                {
                  title: '真实问数',
                  width: 108,
                  render: (_, row) =>
                    row.queryState ? (
                      <Tag
                        color={
                          row.queryState === 'FAILED'
                            ? 'error'
                            : row.queryState === 'PASSED'
                              ? 'success'
                              : 'processing'
                        }
                      >
                        {row.queryState === 'PENDING' ? '验证中' : results[row.queryState]}
                      </Tag>
                    ) : (
                      '—'
                    ),
                },
                {
                  title: '操作',
                  width: 116,
                  render: (_, row) => {
                    // 历史、失败与已裁定结果只回读原技术记录。
                    const judge = judging && resultState(row) === 'PENDING_JUDGMENT';
                    return (
                      <Button
                        id={'release-validation-question-' + row.id}
                        type="link"
                        onClick={() => open(row, judge)}
                      >
                        {judge ? '办理裁定' : '查看结果'}
                      </Button>
                    );
                  },
                },
              ]}
            />
          ) : (
            <Alert type="info" showIcon title="当前账号无法查看此来源的逐题结果和证据" />
          )}
        </>
      ) : (
        <p className="muted">尚未运行验证</p>
      )}
    </section>
  );
}

/**
 * 宽弹窗保留原型的双栏证据与底部裁定操作。
 */
export function ValidationQuestionDialog({
  row,
  recovery = false,
  run,
  path,
  version,
  judge,
  canReadEvidence,
  close,
  refresh,
}: {
  /** 需要核对的单题结果。 */
  row: ValidationQuestion;
  /** 恢复证据来自正式版本而不是待发布候选。 */
  recovery?: boolean;
  /** 该结果对应的验证运行。 */
  run: ValidationRun;
  /** 提交该次裁定的业务路径。 */
  path: string;
  /** 本次核对的业务版本。 */
  version: number;
  /** 是否进入人工裁定状态。 */
  judge: boolean;
  /** 本人当前可以披露候选原文及依据。 */
  canReadEvidence: boolean;
  /** 退出单题工作区。 */
  close: () => void;
  /** 作出裁定后回读验证报告。 */
  refresh: () => Promise<unknown>;
}) {
  const [form] = Form.useForm<{
    /** 本题的通过或失败判断。 */
    decision: 'PASSED' | 'FAILED';
    /** 支持裁定的实际证据。 */
    reason: string;
  }>();
  const { modal } = App.useApp();
  const session = useSession();
  const [baseline] = useState(version);
  const command = useReleaseCommand({
    key: 'dataocean:judgment:' + session.userId + ':' + run.id + ':' + row.id,
    path: path + '/' + run.id + '/results/' + row.id + '/judgment',
    operationCode: 'test-cases.judge',
    parse: (body) => {
      // 核实只使用原题、运行和原页面版本。
      const value = body as Record<string, unknown>;
      return typeof value.expectedVersion === 'number' &&
        (value.decision === 'PASSED' || value.decision === 'FAILED') &&
        typeof value.reason === 'string'
        ? { expectedVersion: value.expectedVersion, decision: value.decision, reason: value.reason }
        : undefined;
    },
    committed: async () => {
      await refresh();
      close();
    },
    conflict: () => void refresh(),
  });
  const administrable =
    judge && canReadEvidence && row.state === 'PENDING_JUDGMENT' && !row.judgment;
  const changed = baseline !== version;

  /**
   * 未提交的裁定内容在明确放弃前留在原窗口。
   */
  function discard() {
    if (command.busy) return;
    if (administrable && form.isFieldsTouched()) {
      modal.confirm({
        title: '放弃本次裁定？',
        content: '已填写的依据将丢失。',
        okText: '放弃修改',
        cancelText: '继续裁定',
        onOk: close,
      });
    } else {
      close();
    }
  }

  return (
    <Modal
      open
      centered
      width={1160}
      title={administrable ? (recovery ? '裁定恢复验证' : '裁定候选结果') : '查看逐题结果'}
      onCancel={discard}
      cancelText={administrable ? '取消' : '关闭'}
      okText={command.pending ? command.action : '确认裁定'}
      okButtonProps={{ disabled: changed && !command.pending }}
      confirmLoading={command.busy}
      footer={!administrable && !command.pending ? (_, { CancelBtn }) => <CancelBtn /> : undefined}
      onOk={() => {
        // 新任务版本不自动重绑到旧证据。
        if (command.pending) command.resolve();
        else if (!changed) form.submit();
      }}
    >
      {/* 题号、题目及本轮证据伴随同一个索引代次。 */}
      <div className="knowledge-validation-heading">
        <strong>{row.question}</strong>
        <small className="muted">
          {run.id} · 题目 r{row.revision}
        </small>
      </div>
      <div
        className={`knowledge-validation-comparison${administrable ? '' : ' knowledge-validation-comparison-readonly'}`}
      >
        <section tabIndex={0} aria-label="预期与判定依据">
          <h3>预期与判定依据</h3>
          {row.expectedMetric ? (
            <MetricValuesTable data={row.expectedMetric} />
          ) : (
            <p className={row.mode === 'NUMERIC' ? 'knowledge-validation-count' : undefined}>
              {row.expected}
            </p>
          )}
          <h4>依据</h4>
          <p>{row.basis}</p>
        </section>
        <section tabIndex={0} aria-label="完整实际结果">
          {/* 用同一标题行对齐两侧数值。问数失败时再对照预期动作。 */}
          <div className="knowledge-validation-outcome">
            <h3>{row.queryState ? '固定规则结果' : '实际结果'}</h3>
            {row.queryState && (
              <Tag
                color={
                  row.queryState === 'PASSED'
                    ? 'success'
                    : row.queryState === 'FAILED'
                      ? 'error'
                      : 'processing'
                }
              >
                {row.queryState === 'PENDING'
                  ? '问数验证中'
                  : row.queryState === 'PASSED'
                    ? '问数通过'
                    : '问数未通过'}
              </Tag>
            )}
          </div>
          {row.actualMetric && <MetricValuesTable data={row.actualMetric} />}
          {row.actualCount !== null && (
            <p className="knowledge-validation-count">{row.actualCount}</p>
          )}
          {row.queryState === 'FAILED' && (
            <Alert
              type="error"
              showIcon
              title={
                '问数预期' +
                (outcomes[row.expectedAction ?? ''] ?? '待核实') +
                '，实际' +
                (outcomes[row.queryOutcome ?? ''] ?? '未取得有效回执')
              }
            />
          )}
          {row.queryState === 'PASSED' && row.mode === 'EXPLANATION' && (
            <p>{outcomes[row.queryOutcome ?? ''] ?? '已核实'}，未派发业务 SQL</p>
          )}
          {row.failureCode && (
            <Alert
              showIcon
              type="warning"
              title={failureLabels[row.failureCode] ?? '未取得可核实的结果'}
            />
          )}
          {row.statement && (
            <details>
              <summary>固定对账 SQL</summary>
              <pre>{row.statement}</pre>
            </details>
          )}
          {canReadEvidence &&
            row.evidence.map((fragment) => (
              <div key={fragment.ordinal} className="knowledge-validation-excerpt">
                <h4>
                  {recovery ? '正式片段' : '候选片段'} {fragment.ordinal + 1}
                </h4>
                <p>{fragment.body}</p>
                {fragment.evidence.length > 0 && (
                  <ValidationReferences references={fragment.evidence} />
                )}
              </div>
            ))}
          {row.judgment && (
            <Alert
              type="info"
              title={'人工裁定 · ' + results[row.judgment.decision]}
              description={
                <>
                  {canReadEvidence && row.judgment.reason && <p>{row.judgment.reason}</p>}
                  <small>
                    裁定人 {row.judgment.decidedBy} · {displayTime(row.judgment.decidedAt)}
                  </small>
                </>
              }
            />
          )}
          {!row.actualMetric &&
            row.actualCount === null &&
            row.evidence.length === 0 &&
            !row.failureCode && (
              <p className="muted">
                {canReadEvidence ? '暂无实际结果' : '候选原文仅供获准查看知识文档的人员阅读'}
              </p>
            )}
        </section>
      </div>
      {changed && administrable && (
        <Alert type="warning" showIcon title="任务已变化，请返回查看当前运行后再裁定。" />
      )}
      {command.note && (
        <Alert type={command.pending ? 'warning' : 'error'} showIcon title={command.note} />
      )}
      {administrable && (
        <Form
          form={form}
          layout="vertical"
          disabled={!!command.pending}
          className="knowledge-validation-decision"
          scrollToFirstError={{ focus: true }}
          onFinish={({ decision, reason }) =>
            command.submit({ expectedVersion: baseline, decision, reason: reason.trim() })
          }
        >
          {/* 结论和实际判断依据一起提交。 */}
          <Form.Item
            name="decision"
            label="裁定结论"
            rules={[{ required: true, message: '请选择裁定结论' }]}
          >
            <Radio.Group
              optionType="button"
              options={[
                { label: '通过', value: 'PASSED' },
                { label: '未通过', value: 'FAILED' },
              ]}
            />
          </Form.Item>
          <Form.Item
            name="reason"
            label="裁定依据"
            rules={[{ required: true, whitespace: true, message: '请填写裁定依据' }]}
          >
            <Input.TextArea rows={2} maxLength={300} showCount />
          </Form.Item>
        </Form>
      )}
    </Modal>
  );
}
/**
 * 预期与实测以相同日期顺序展示，单位和缺测状态可以逐项核对。
 */
function MetricValuesTable({
  data,
}: {
  /** 要对照的逐日或单值指标结果。 */
  data: MetricValues;
}) {
  return (
    <Table
      size="small"
      rowKey="date"
      pagination={false}
      dataSource={data.points}
      columns={[
        { title: '业务日期', dataIndex: 'date' },
        {
          title: data.unit ? `数值（${data.unit}）` : '数值',
          render: (_, point) => metricPointText(point),
        },
      ]}
    />
  );
}
