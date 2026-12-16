import { SearchOutlined } from '@ant-design/icons';
import { DetailDialog } from '../../shared/DetailDialog';
import { useEffect } from 'react';
import { Button, Descriptions, Form, Input, Select, Space, Tabs } from 'antd';
import type { TableProps } from 'antd';
import dayjs, { type Dayjs } from 'dayjs';
import { useQuery } from '@tanstack/react-query';
import { Link, useSearchParams } from 'react-router';
import { api, queryString } from '../../shared/api';
import { RecordTable } from '../../shared/RecordTable';
import { QueryDateRange } from '../../shared/QueryDateRange';
import { inputClear, selectSearchIcon } from '../../shared/controlAccessibility';
import { displayTime, Status } from '../../shared/Records';
import { useSession } from '../../shared/session';
import type { Page } from '../../shared/contracts';
import { modelFailureLabels, modelNodeInfo, modelProtocols, type ModelConfig } from './types';

/**
 * 调用记录复用配置的字段含义，历史缺项显示未知。
 */
interface ModelCall {
  /**
   * 调用记录 ID。
   */
  id: string;
  /**
   * 实际用于当次调用的业务节点。
   */
  nodeCode: string;
  /**
   * 当次配置名称。
   */
  configName: string | null;
  /**
   * 当次使用的协议，早期联调记录可能未知。
   */
  protocol: ModelConfig['protocol'] | null;
  /**
   * 调用绑定的配置修订号。
   */
  revision: number | null;
  /**
   * 提供方报告的实际模型。
   */
  modelName: string | null;
  /**
   * 当次模型修订记录的服务地址。
   */
  endpoint: string | null;
  /**
   * 调用执行状态。
   */
  state: string;
  /**
   * 已知诊断原因。
   */
  failureCode: string | null;
  /**
   * 实际耗时，毫秒。
   */
  elapsedMs: number | null;
  /**
   * 输入 token 数。
   */
  inputTokens: number | null;
  /**
   * 输出 token 数。
   */
  outputTokens: number | null;
  /**
   * 可披露的上下文裁剪原因编码。
   */
  inputLimits?: string | null;
  /**
   * 调用的 UTC 时间。
   */
  recordedAt: string;
}

/**
 * 诊断只显示限制原因，原始资料和列名沿用治理权限。
 */
const inputLimitLabels: Record<string, string> = {
  COLUMN_LIMIT: '结构列数超过上限',
  INPUT_BUDGET: '部分上下文超出输入预算',
  ATTACHMENT_UNAVAILABLE: '部分附件未能提取文本',
};

/**
 * 早期调用记录中的节点编码也按当次业务职责显示。
 */
function displayCallNode(code: string) {
  const node = code === 'TABLE_EXPLANATION' ? 'table-description' : code;
  return modelNodeInfo[node]?.name ?? code;
}

// 状态编码与模型运行概览的下钻指标一致。
const callResults = [
  { value: 'succeeded', label: '成功' },
  { value: 'failed', label: '失败' },
  { value: 'uncertain', label: '待核查' },
];

// 节点按调用时的职责筛选，不依赖当前模型配置的查看权限或启用状态。
const nodeOptions = Object.entries(modelNodeInfo).map(([value, node]) => ({
  value,
  label: node.name,
}));

/**
 * 未提交的筛选条件保留在表单内，日期按上海业务日成对提交。
 */
type CallFilters = {
  /** 当次配置名称或实际模型标识。 */
  keyword?: string;
  /** 对应调用节点。 */
  nodeCode?: string;
  /** 结果分类，与概览使用同一编码。 */
  metric?: string;
  /** 首尾日期均包含。 */
  period?: [Dayjs | null, Dayjs | null];
};

/**
 * 日期不完整或倒置时保留输入，避免把用户输入自动交换后发起查询。
 */
async function validatePeriod(_: unknown, period: CallFilters['period']) {
  const [start, end] = period ?? [];
  if (!start && !end) return;
  if (!start || !end) throw new Error('请填写完整的起止日期');
  if (start.isAfter(end, 'day')) throw new Error('开始日期不能晚于结束日期');
  if (start.isBefore(end.subtract(10, 'year'), 'day')) throw new Error('日期范围不能超过十年');
}

/**
 * 结果待核查保留独立诊断口径，不算作已明确失败。
 */
function callStatus(record: ModelCall) {
  if (record.state === 'SUCCEEDED') return <Status value="SUCCEEDED" label="成功" />;
  if (record.failureCode === 'MODEL_RESULT_UNKNOWN')
    return <Status value="PENDING" label="待核查" />;
  return <Status value={record.state} label="失败" />;
}

/**
 * 显示真实调用及使用的历史配置修订。
 */
export function ModelCallsPage() {
  const [params, setParams] = useSearchParams();
  const [form] = Form.useForm<CallFilters>();
  const session = useSession();
  // 地址只保存已提交条件，返回概览的原始期间不参与调用记录查询。
  const keyword = params.get('keyword') ?? undefined;
  const nodeCode = params.get('nodeCode') ?? undefined;
  const fromDate = params.get('fromDate');
  const toDate = params.get('toDate');
  const metric = params.get('metric') ?? undefined;
  const asOf = params.get('asOf');
  const pageNum = Number(params.get('pageNum') ?? 1);
  const pageSize = Number(params.get('pageSize') ?? 10);
  const search = queryString({
    pageNum,
    pageSize,
    keyword,
    nodeCode,
    metric,
    fromDate,
    toDate,
    asOf,
  });
  const today = dayjs(
    new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date()),
  );
  const overview =
    '/model-overview?' +
    queryString({
      period: params.get('overviewPeriod'),
      fromDate: params.get('overviewFromDate'),
      toDate: params.get('overviewToDate'),
    });
  const calls = useQuery({
    queryKey: ['model-calls', session.userId, search],
    queryFn: ({ signal }) => api<Page<ModelCall>>(`/models/calls?${search}`, { signal }),
  });
  const detail = calls.isSuccess
    ? calls.data.items.find((item) => item.id === params.get('detail'))
    : undefined;

  useEffect(() => {
    // 同步下钻和前进后退，仅翻页或查看详情时不覆盖未提交输入。
    form.setFieldsValue({
      keyword,
      nodeCode,
      metric,
      period: fromDate && toDate ? [dayjs(fromDate), dayjs(toDate)] : undefined,
    });
  }, [form, keyword, nodeCode, metric, fromDate, toDate]);

  /**
   * 同期筛选保留概览快照，主动更改日期时使用新期间的实际截止时间。
   */
  function apply(values: CallFilters) {
    const start = values.period?.[0]?.format('YYYY-MM-DD');
    const end = values.period?.[1]?.format('YYYY-MM-DD');
    setParams(
      queryString({
        keyword: values.keyword?.trim(),
        nodeCode: values.nodeCode,
        metric: values.metric,
        fromDate: start,
        toDate: end,
        asOf: start && start === fromDate && end === toDate ? asOf : undefined,
        overviewPeriod: params.get('overviewPeriod'),
        overviewFromDate: params.get('overviewFromDate'),
        overviewToDate: params.get('overviewToDate'),
        pageNum: 1,
        pageSize,
      }),
    );
    form.focusField('keyword');
  }

  /**
   * 重置同时清除待提交输入和原下钻限制，保留页容量及返回路径。
   */
  function reset() {
    form.resetFields();
    apply({});
  }

  /**
   * 详情仅回看当前可读页中的历史快照，不按当前配置重新拼装。
   */
  function selectDetail(id?: string) {
    const next = new URLSearchParams(params);
    if (id) next.set('detail', id);
    else next.delete('detail');
    setParams(next, { replace: true });
  }
  // 调用节点以当次回执为准。
  const columns: TableProps<ModelCall>['columns'] = [
    {
      title: '当次模型 / 修订',
      width: 200,
      ellipsis: true,
      // 当次配置与实际返回的模型名可分别命中关键词，不使用现行配置补齐历史。
      render: (_, row) => (
        <div className="model-call-identity">
          <span className="cell-text" title={row.configName ?? row.modelName ?? undefined}>
            {row.configName ?? row.modelName ?? '未知'}
          </span>
          <small className="table-secondary" title={row.modelName ?? undefined}>
            {[
              row.revision !== null ? `r${row.revision}` : null,
              row.configName && row.modelName !== row.configName ? row.modelName : null,
            ]
              .filter(Boolean)
              .join(' · ')}
          </small>
        </div>
      ),
    },
    {
      title: '节点',
      width: 130,
      render: (_, row) => displayCallNode(row.nodeCode),
    },
    {
      title: '接口格式',
      width: 180,
      render: (_, row) => (row.protocol ? modelProtocols[row.protocol] : '未知'),
    },
    {
      title: '状态',
      width: 100,
      render: (_, row) => callStatus(row),
    },
    { title: '发生时间', width: 175, render: (_, row) => displayTime(row.recordedAt) },
    {
      title: '操作',
      width: 120,
      fixed: 'right',
      className: 'record-actions-cell',
      render: (_, row) => (
        <Button type="link" onClick={() => selectDetail(row.id)}>
          查看详情
        </Button>
      ),
    },
  ];
  return (
    <section className="record-page" aria-label="调用记录与故障">
      {/* 已接入的调用记录独立成页签，配置变更和全局测试记录仍需业务接入。 */}
      <div className="model-call-tabs">
        <Tabs
          activeKey="calls"
          items={[
            { key: 'calls', label: '调用记录' },
            {
              key: 'connection',
              label: (
                <span className="muted">
                  连接测试<span className="call-tab-reason">（仅在模型详情查看）</span>
                </span>
              ),
              disabled: true,
            },
            {
              key: 'revisions',
              label: (
                <span className="muted">
                  配置变更<span className="call-tab-reason">（暂未接入）</span>
                </span>
              ),
              disabled: true,
            },
          ]}
        />
        {/* 从概览进入时，返回操作与页签分开布局，窄窗口可独立换行。 */}
        {(params.has('overviewPeriod') || asOf) && (
          <Space wrap>
            {asOf && dayjs(asOf).isValid() && (
              <span className="muted">截至 {displayTime(asOf)}</span>
            )}
            <Link to={overview}>返回模型运行概览</Link>
          </Space>
        )}
      </div>
      {/* 查询条件按表头顺序排列，日期和查询操作在窄窗口成组换行。 */}
      <section className="panel query-panel compact-query" aria-label="调用记录查询">
        <Form form={form} layout="inline" onFinish={apply} scrollToFirstError={{ focus: true }}>
          <Form.Item name="keyword">
            <Input
              aria-label="配置名称或实际模型"
              placeholder="配置名称或实际模型"
              maxLength={120}
              allowClear={inputClear}
              prefix={<SearchOutlined aria-hidden />}
            />
          </Form.Item>
          <Form.Item name="nodeCode">
            <Select
              aria-label="调用节点"
              placeholder="全部节点"
              allowClear
              options={nodeOptions}
              showSearch={{ searchIcon: selectSearchIcon, optionFilterProp: ['label', 'value'] }}
            />
          </Form.Item>
          <Form.Item name="metric" className="status-query">
            <Select aria-label="调用状态" placeholder="全部状态" allowClear options={callResults} />
          </Form.Item>
          <div className="query-tail">
            <Form.Item name="period" rules={[{ validator: validatePeriod }]}>
              <QueryDateRange
                label="发生日期"
                order={false}
                allowEmpty={[true, true]}
                maxDate={today}
              />
            </Form.Item>
            <Space>
              <Button htmlType="submit">查询</Button>
              <Button onClick={reset}>重置</Button>
            </Space>
          </div>
        </Form>
      </section>
      {/* 诊断列表使用共用分页和空态。 */}
      <div className="panel records-panel">
        <RecordTable
          rowKey="id"
          columns={columns}
          dataSource={calls.data?.items}
          loading={calls.isPending}
          error={calls.error}
          filtered={Boolean(keyword || nodeCode || metric || fromDate || toDate)}
          onReset={reset}
          emptyDescription="暂无模型调用记录"
          retry={() => void calls.refetch()}
          pagination={{
            current: calls.data?.pageNum ?? pageNum,
            pageSize: calls.data?.pageSize ?? pageSize,
            total: calls.data?.total,
            onChange: (page, size) => {
              // 只替换分页参数，查询与概览定位保持原样。
              const next = new URLSearchParams(params);
              next.set('pageNum', String(page));
              next.set('pageSize', String(size));
              next.delete('detail');
              setParams(next);
            },
          }}
        />
      </div>
      {/* 详情仅显示当次配置元数据和可披露的调用事实。 */}
      {detail && (
        <DetailDialog title="调用详情" width={720} close={() => selectDetail()}>
          <Descriptions
            className="model-detail-values"
            column={2}
            layout="vertical"
            colon={false}
            items={[
              { key: 'config', label: '配置名称（当次）', children: detail.configName ?? '未知' },
              { key: 'node', label: '节点', children: displayCallNode(detail.nodeCode) },
              {
                key: 'status',
                label: '调用状态',
                children: callStatus(detail),
              },
              {
                key: 'format',
                label: '接口格式',
                children: detail.protocol ? modelProtocols[detail.protocol] : '未知',
              },
              { key: 'model', label: '实际模型', children: detail.modelName ?? '未知' },
              {
                key: 'revision',
                label: '当次配置修订',
                children: detail.revision ? `r${detail.revision}` : '未知',
              },
              { key: 'time', label: '发生时间', children: displayTime(detail.recordedAt) },
              {
                key: 'elapsed',
                label: '耗时',
                children: detail.elapsedMs === null ? '未知' : `${detail.elapsedMs} 毫秒`,
              },
              {
                key: 'usage',
                label: '用量',
                span: 2,
                children: `输入 ${detail.inputTokens ?? '未知'} · 输出 ${detail.outputTokens ?? '未知'} Token`,
              },
              { key: 'endpoint', label: '服务 URL', children: detail.endpoint ?? '未知', span: 2 },
              ...(detail.inputLimits
                ? [
                    {
                      key: 'input-limits',
                      label: '输入范围',
                      span: 2,
                      children: detail.inputLimits
                        .split(',')
                        .map((code) => inputLimitLabels[code])
                        .filter(Boolean)
                        .join('、'),
                    },
                  ]
                : []),
              ...(detail.failureCode
                ? [
                    {
                      key: 'cause',
                      label: '原因',
                      span: 2,
                      // 未结算的回执可能没有实际模型名，按现有调用线索引导排查。
                      children:
                        detail.failureCode === 'MODEL_RESULT_UNKNOWN'
                          ? '尚未收到明确结果。请按发生时间、节点和当次配置修订核对服务日志，再比对提供方的请求日志与用量记录，确认是否已执行后再决定是否重试。'
                          : (modelFailureLabels[detail.failureCode] ?? '模型调用未完成'),
                    },
                  ]
                : []),
            ]}
          />
        </DetailDialog>
      )}
    </section>
  );
}
