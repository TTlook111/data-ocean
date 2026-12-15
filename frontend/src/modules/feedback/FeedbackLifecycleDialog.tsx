import { Alert, Button, Descriptions, Form, Input, Modal, Select, type SelectProps } from 'antd';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useDeferredValue, useEffect, useRef, useState, type ComponentRef } from 'react';
import { selectSearchIcon, useAppFeedback } from '../../shared/controlAccessibility';
import { api, ApiError, queryString } from '../../shared/api';
import { displayTime } from '../../shared/Records';
import { applyFormError } from '../../shared/formErrors';
import { useReturnFocus } from '../../shared/useReturnFocus';
import type { Page } from '../../shared/contracts';
import {
  isSupplementPending,
  statusLabels,
  type FeedbackMergePreview,
  type FeedbackSimilarityCandidate,
  type FeedbackSupplementDisposition,
  type Issue,
  type IssueDetail,
} from './types';
import { useFeedbackCommand } from './useFeedbackCommand';

/**
 * 原事项及主事项的人工办理动作。
 */
export type LifecycleAction = 'supplement' | 'dispose-supplement' | 'merge' | 'unmerge' | 'reopen';

/**
 * 表单通过正式接口复用当前权限及错误回查。
 */
const actions = {
  supplement: {
    label: '请求用户补充',
    path: 'supplement-requests',
    operation: 'feedback.process',
    reason: '需要补充的业务信息',
  },
  'dispose-supplement': {
    label: '处置补充请求',
    path: 'supplement-requests',
    operation: 'feedback.process',
    reason: '处置原因',
  },
  merge: {
    label: '合并重复事项',
    path: 'merges',
    operation: 'feedback.assign',
    reason: '相同根因和处理范围的依据',
  },
  unmerge: {
    label: '纠正合并',
    path: 'merge-corrections',
    operation: 'feedback.assign',
    reason: '纠正依据',
  },
  reopen: {
    label: '凭新证据重开',
    path: 'reopens',
    operation: 'feedback.process',
    reason: '新证据或同范围复发依据',
  },
} as const;

/**
 * 同一表单用于选择原问或主事项，草稿始终绑定打开时的事项版本。
 */
type Fields = {
  /** 补充所属原问题。 */
  requestId?: string;
  /** 撤回请求或记录无法获得补充的选择。 */
  disposition?: FeedbackSupplementDisposition;
  /** 合并目标主事项编号。 */
  targetId?: string;
  /** 操作所需的说明。 */
  reason: string;
};

/**
 * 原问可见时并列反馈类型，否则类型已在首行展示。
 */
function mergeContext(
  issue: Pick<Issue, 'summary' | 'status'>,
  preview?: FeedbackMergePreview | null,
) {
  return [
    preview && issue.summary,
    preview?.asker,
    preview?.askedAt && displayTime(preview.askedAt),
    statusLabels[issue.status],
  ]
    .filter(Boolean)
    .join(' · ');
}

/**
 * 核对时展开原问，便于比较开头相同的长问题。
 */
function mergeReview(issue: Issue) {
  return (
    <div className="feedback-merge-review">
      <strong>#{issue.id}</strong>
      <div>{issue.preview?.question ?? issue.summary ?? issue.sourceName}</div>
      <span>{mergeContext(issue, issue.preview)}</span>
    </div>
  );
}

/**
 * 补充、合并、纠正与重开都在原事项详情中办理。
 */
export function FeedbackLifecycleDialog({
  detail,
  kind,
  supplementId,
  close,
  refresh,
}: {
  /** 主事项与关联事项的当前关系。 */
  detail: IssueDetail;
  /** 本次补充、合并或重开动作。 */
  kind: LifecycleAction;
  /** 待处置的确切补充请求。 */
  supplementId?: string;
  /** 退出本次操作。 */
  close: () => void;
  /** 保存完成时标记已确认的写入，普通重读不产生队列返回反馈。 */
  refresh: (reason?: 'saved') => Promise<IssueDetail | undefined>;
}) {
  useReturnFocus();
  const [form] = Form.useForm<Fields>();
  const { message } = useAppFeedback();
  const [version, setVersion] = useState(detail.version);
  const [busy, setBusy] = useState(false);
  const [stale, setStale] = useState(false);
  const { uncertain, send } = useFeedbackCommand(refresh);
  const [error, setError] = useState<string | null>(null);
  const [keyword, setKeyword] = useState('');
  const search = useDeferredValue(keyword.trim());
  const [proposal, setProposal] = useState<{
    /** 核对时保留的表单内容。 */
    fields: Fields;
    /** 用于检测合并目标是否变化的版本。 */
    targetVersion: number;
    /** 与目标版本一起固定的主事项。 */
    target: Issue;
  }>();
  const inFlight = useRef(false);
  const confirmButton = useRef<ComponentRef<typeof Button>>(null);
  const lifecycle = detail.lifecycle;
  const targets = lifecycle?.supplementTargets ?? [];
  const action = actions[kind];
  const merge = kind === 'merge';
  const disposing = kind === 'dispose-supplement';
  const requestToDispose = lifecycle?.supplements.find((item) => item.id === supplementId);
  const allows =
    kind === 'supplement'
      ? targets.length > 0
      : Boolean(
          disposing
            ? lifecycle?.canDisposeSupplement &&
                requestToDispose &&
                isSupplementPending(requestToDispose)
            : kind === 'merge'
              ? lifecycle?.canMerge
              : kind === 'unmerge'
                ? lifecycle?.canUnmerge
                : lifecycle?.canReopen,
        );
  const candidates = useQuery({
    queryKey: ['feedback-merge-candidates', detail.issue.sourceId, search],
    enabled: merge && allows,
    // 关闭弹窗和切换搜索词时释放原问，每次进入都重新核权。
    gcTime: 0,
    refetchOnMount: 'always',
    retry: false,
    queryFn: ({ signal }) =>
      api<Page<Issue>>(
        '/feedback/issues?' +
          queryString({
            sourceId: detail.issue.sourceId,
            scope: 'MERGE',
            keyword: search,
            pageSize: 30,
          }),
        { signal },
      ),
  });
  const similarity = useMutation({
    gcTime: 0,
    retry: false,
    // 仅在用户点击查找时外发一次，不随对话框打开或搜索词变化触发。
    mutationFn: () =>
      api<FeedbackSimilarityCandidate[]>(`/feedback/issues/${detail.issue.id}/similarity`, {
        method: 'POST',
      }),
  });
  // 刷新失败时查询库仍可能保留上次数据，只展示本次核权成功的结果。
  const ready =
    allows &&
    !stale &&
    search === keyword.trim() &&
    candidates.isFetchedAfterMount &&
    candidates.isSuccess &&
    candidates.fetchStatus === 'idle';
  const { isSuccess: hasSuggestions, reset: resetSuggestions } = similarity;
  const discardSuggestions =
    !allows || stale || Boolean(keyword.trim()) || candidates.isRefetching || candidates.isError;
  useEffect(() => {
    // 手动搜索或重新核权后丢弃旧推荐，清空搜索词也不能恢复旧原问。
    if (hasSuggestions && discardSuggestions) {
      resetSuggestions();
    }
  }, [hasSuggestions, discardSuggestions, resetSuggestions]);
  const suggested = ready && !search ? (similarity.data ?? []) : [];
  // 推荐可能在手动分页之外，类型和状态以推荐接口本次核权结果为准。
  const suggestedOptions = suggested.map((entry) => ({
    value: entry.id,
    label: `#${entry.id} · ${entry.question}`,
    context: mergeContext(entry, entry),
  }));
  const suggestedIds = new Set(suggested.map((entry) => entry.id));
  const manualOptions = (ready ? candidates.data.items : [])
    .filter((entry) => entry.id !== detail.issue.id && !suggestedIds.has(entry.id))
    .map((entry) => ({
      value: entry.id,
      label: `#${entry.id} · ${entry.preview?.question ?? entry.summary ?? entry.sourceName}`,
      context: mergeContext(entry, entry.preview),
    }));
  const mergeOptions: SelectProps<string>['options'] =
    suggested.length > 0
      ? [
          { label: '相似候选', options: suggestedOptions },
          { label: '其他同源事项', options: manualOptions },
        ]
      : manualOptions;
  useEffect(() => {
    // 核对页替换了表单正文，将键盘焦点移至确认按钮。
    if (proposal) confirmButton.current?.focus({ preventScroll: true });
  }, [proposal]);

  /**
   * 确认后的动作沿用固定的两端版本，回包不明时使用原编号和原提案。
   */
  async function submit(fields: Fields) {
    if (inFlight.current || stale || (!allows && !uncertain)) return;
    inFlight.current = true;
    if (merge && !proposal && !uncertain) {
      setError(null);
      setBusy(true);
      try {
        // 用本次提交字段读取主事项，避免快速选中后跟随表单监听的旧版本。
        const main = await api<IssueDetail>('/feedback/issues/' + fields.targetId);
        setProposal({
          fields,
          targetVersion: main.version,
          target: main.issue,
        });
      } catch {
        setError('暂时无法核对主事项');
      } finally {
        inFlight.current = false;
        setBusy(false);
      }
      return;
    }
    const reviewed = proposal?.fields ?? fields;
    const body =
      kind === 'supplement'
        ? {
            expectedVersion: version,
            requestId: reviewed.requestId,
            prompt: reviewed.reason.trim(),
          }
        : {
            expectedVersion: version,
            reason: reviewed.reason.trim(),
            ...(disposing ? { disposition: reviewed.disposition } : {}),
            ...(proposal
              ? { targetId: reviewed.targetId, targetVersion: proposal.targetVersion }
              : {}),
          };
    setBusy(true);
    setError(null);
    try {
      await send(
        `/feedback/issues/${detail.issue.id}/${action.path}${disposing ? `/${supplementId}/dispositions` : ''}`,
        body,
        action.operation,
      );
      await refresh('saved');
      message.success(
        kind === 'supplement'
          ? '已请求补充'
          : disposing
            ? '已处置补充请求'
            : kind === 'merge'
              ? '已合并到主事项'
              : kind === 'unmerge'
                ? '已解除合并'
                : '已重开事项',
      );
      close();
    } catch (failure) {
      if (failure instanceof ApiError) {
        // 业务冲突需要用户重新读取所见版本，再决定本次提案。
        setProposal(undefined);
        if (failure.code === 409001) setStale(true);
        else setError(applyFormError(form, failure));
      } else {
        setError('提交结果暂未确认，可使用原编号核对并重试');
      }
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  /**
   * 读取原事项最新版本，下一次核对重新读取主事项版本。
   */
  async function reload() {
    const current = await refresh();
    if (current) {
      setVersion(current.version);
      setStale(false);
    }
  }

  return (
    <Modal
      centered
      open
      rootClassName="feedback-dialog-root"
      width={proposal ? 760 : 640}
      className="feedback-reference-dialog"
      title={proposal ? '核对合并范围' : action.label}
      onCancel={busy ? undefined : close}
      mask={{ closable: false }}
      footer={[
        <Button
          key="cancel"
          disabled={busy}
          onClick={() => {
            if (proposal && !uncertain) setProposal(undefined);
            else close();
          }}
        >
          {proposal && !uncertain ? '返回修改' : '取消'}
        </Button>,
        <Button
          key="submit"
          type="primary"
          ref={confirmButton}
          loading={busy}
          disabled={stale || (!allows && !uncertain)}
          onClick={() => {
            if (proposal || uncertain) void submit(proposal?.fields ?? { reason: '' });
            else form.submit();
          }}
        >
          {uncertain ? '核对并重试' : proposal ? '确认合并' : merge ? '核对合并范围' : action.label}
        </Button>,
      ]}
    >
      {/* 合并核对明确两端、证据及原始记录的归属。 */}
      {proposal && (
        <Descriptions
          bordered
          layout="vertical"
          column={2}
          items={[
            { key: 'main', label: '保留为主事项', children: mergeReview(proposal.target) },
            { key: 'member', label: '合并到主事项', children: mergeReview(detail.issue) },
            { key: 'reason', label: '合并依据', span: 2, children: proposal.fields.reason },
          ]}
        />
      )}
      {stale && (
        <Alert
          type="warning"
          showIcon
          title="事项已更新"
          action={
            <Button size="small" onClick={() => void reload()}>
              读取最新版本
            </Button>
          }
        />
      )}
      {!allows && <Alert type="warning" showIcon title="当前事项已无法执行此操作" />}
      {error && <Alert type="error" showIcon title={error} />}
      <Form<Fields>
        form={form}
        layout="vertical"
        hidden={Boolean(proposal)}
        disabled={busy || uncertain || !allows}
        initialValues={{ requestId: targets.length === 1 ? targets[0].requestId : undefined }}
        scrollToFirstError={{ focus: true }}
        onFinish={(fields) => void submit(fields)}
      >
        {/* 原问按原提问人、事项和获准问题文本区分。 */}
        {kind === 'supplement' && (
          <Form.Item name="requestId" label="原提问人与问题" rules={[{ required: true }]}>
            <Select
              virtual={false}
              options={targets.map((entry) => ({
                value: entry.requestId,
                label: `${entry.name} · #${entry.issueId}${entry.question ? ' · ' + entry.question : ''}`,
              }))}
            />
          </Form.Item>
        )}
        {/* 标明被处置的原事项，确保结束的是这条请求的等待。 */}
        {disposing && (
          <>
            <Descriptions
              column={1}
              items={[
                {
                  key: 'issue',
                  label: '原事项',
                  children: `#${requestToDispose?.issueId ?? detail.issue.id}`,
                },
                {
                  key: 'prompt',
                  label: '补充请求',
                  children: requestToDispose?.prompt ?? '内容受限',
                },
              ]}
            />
            <Alert type="warning" showIcon title="处置后原提问人将无法回复这条请求" />
            <Form.Item
              name="disposition"
              label="处置方式"
              rules={[{ required: true, message: '请选择处置方式' }]}
            >
              <Select
                virtual={false}
                options={[
                  { value: 'WITHDRAWN', label: '撤回补充请求' },
                  { value: 'UNAVAILABLE', label: '无法取得补充' },
                ]}
              />
            </Form.Item>
          </>
        )}
        {/* 只从同源未结事项选择主事项，按编号或摘要搜索。 */}
        {merge && (
          <Form.Item
            name="targetId"
            label="同源主事项"
            rules={[{ required: true }]}
            extra={
              // 推荐失败时仍可按编号、反馈类型和可见原问搜索。
              <>
                <Button
                  type="link"
                  size="small"
                  loading={similarity.isPending}
                  disabled={!allows || stale || uncertain}
                  onClick={() => {
                    // 清除搜索词，返回可看见推荐组的默认选择范围。
                    setKeyword('');
                    similarity.mutate();
                  }}
                >
                  查找相似事项
                </Button>
                <span role={similarity.isError ? 'alert' : 'status'}>
                  {similarity.isError
                    ? similarity.error.message
                    : similarity.isSuccess && similarity.data.length === 0
                      ? '没有找到相似事项'
                      : similarity.isSuccess
                        ? `找到 ${similarity.data.length} 条相似候选`
                        : ''}
                </span>
              </>
            }
          >
            <Select<string>
              virtual={false}
              showSearch={{
                searchIcon: selectSearchIcon,
                filterOption: false,
                searchValue: keyword,
                onSearch: setKeyword,
              }}
              placeholder="搜索事项编号、反馈类型或原问题"
              loading={candidates.isFetching}
              notFoundContent={
                candidates.isError ? '主事项读取失败' : ready ? '无匹配事项' : '正在读取主事项'
              }
              // 组件会缓存已选标签，核权期间或候选不再可见时仅显示编号。
              labelRender={({ value }) =>
                [...suggestedOptions, ...manualOptions].find((entry) => entry.value === value)
                  ?.label ?? `#${value}`
              }
              options={mergeOptions}
              // 选中后保留紧凑标签，下拉内另列类型、提问人、时间和状态。
              optionRender={({ label, data }) => (
                <div className="feedback-merge-option">
                  <div>{label}</div>
                  <span>{data.context}</span>
                </div>
              )}
            />
          </Form.Item>
        )}
        <Form.Item
          name="reason"
          label={action.reason}
          rules={[{ required: true, whitespace: true }]}
        >
          <Input.TextArea rows={4} maxLength={1000} />
        </Form.Item>
      </Form>
    </Modal>
  );
}
