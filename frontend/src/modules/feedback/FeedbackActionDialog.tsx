import { Alert, Button, Checkbox, Descriptions, Form, Input, Modal, Select } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useDeferredValue, useEffect, useRef, useState, type ComponentRef } from 'react';
import { selectSearchIcon, useAppFeedback } from '../../shared/controlAccessibility';
import { ApiError, api, queryString } from '../../shared/api';
import { applyFormError } from '../../shared/formErrors';
import { useReturnFocus } from '../../shared/useReturnFocus';
import type { Page } from '../../shared/contracts';
import { directions, type FeedbackTask, type IssueDetail } from './types';
import { useFeedbackCommand } from './useFeedbackCommand';

/**
 * 分派、核查和任务协调用同一组版本、回执与焦点处理。
 */
export type FeedbackAction = 'assign' | 'review' | 'add-task' | 'assign-task' | 'task-status';

/** 候选只包含空闲筛选和分派所需的公开身份。 */
type Candidate = {
  /** 目标办理人编号。 */
  id: string;
  /** 人员选择器显示的姓名。 */
  displayName: string;
  /** 用于区分同名人员的登录名。 */
  username: string;
};

/** 表单草稿的归属由打开时的事项与版本固定。 */
type Fields = {
  /** 拟指派的办理人编号。 */
  assigneeId?: string;
  /** 首次分派时记录的判断方向。 */
  direction?: keyof typeof directions;
  /** 本次分派或调整的原因。 */
  reason?: string;
  /** 核实问题归因的业务依据。 */
  basis?: string;
  /** 办理人核实的实际成因。 */
  rootCause?: string;
  /** 退出类型或恢复后的在办状态。 */
  status?: FeedbackTask['status'];
  /** 退出后剩余影响及跟进安排。 */
  remainingImpact?: string;
  /** 本次退出已确认无未覆盖影响。 */
  remainingImpactCovered?: boolean;
};

/**
 * 分派先核对所选人员和依据，核查记录可直接保存。
 */
export function FeedbackActionDialog({
  kind,
  detail,
  task,
  refresh,
  close,
}: {
  /** 区分分派、核查和相关办理动作。 */
  kind: FeedbackAction;
  /** 当前事项及其可见办理资格。 */
  detail: IssueDetail;
  /** 指定独立任务时只操作该任务。 */
  task?: FeedbackTask;
  /** 保存完成时标记已确认的写入，普通重读不产生队列返回反馈。 */
  refresh: (reason?: 'saved') => Promise<IssueDetail | undefined>;
  /** 取消办理并回到原事项。 */
  close: () => void;
}) {
  useReturnFocus();
  const [form] = Form.useForm<Fields>();
  const { message } = useAppFeedback();
  const [version, setVersion] = useState(detail.version);
  const [keyword, setKeyword] = useState('');
  const search = useDeferredValue(keyword.trim());
  const [preview, setPreview] = useState<Fields>();
  const [assignee, setAssignee] = useState<{
    /** 当前选定的人员编号。 */
    value: string;
    /** 回显选定人员时使用的名称。 */
    label: string;
  }>();
  const [busy, setBusy] = useState(false);
  const [conflict, setConflict] = useState(false);
  const { uncertain, send, reset } = useFeedbackCommand(refresh);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);
  const confirmButton = useRef<ComponentRef<typeof Button>>(null);
  const adding = kind === 'add-task';
  const assigningTask = kind === 'assign-task';
  const replacing = assigningTask && Boolean(task?.hasRemainingImpact);
  const disposition = kind === 'task-status';
  const assigning = kind === 'assign' || adding || assigningTask;
  const reassigning = assigningTask || (kind === 'assign' && Boolean(detail.issue.assigneeId));
  const transferring = kind === 'assign' && reassigning;
  const initialAssignment = kind === 'assign' && !reassigning;
  const transferAssignee = Form.useWatch('assigneeId', form);
  const transferReason = Form.useWatch('reason', form);
  const exited = task?.status === 'NO_CHANGE' || task?.status === 'CANCELLED';
  const [restoring] = useState(exited);
  const guidedCancellation = disposition && !restoring && Boolean(detail.knowledgeWorkflow);
  const dispositionLabel = restoring
    ? '恢复办理'
    : guidedCancellation
      ? '取消关联任务'
      : '退出任务';
  const reasonLabel = adding
    ? '任务范围'
    : disposition
      ? guidedCancellation
        ? '取消原因'
        : '办理依据'
      : transferring
        ? '转派依据'
        : '分派依据';
  const assigneeLabel = transferring ? '接手人' : initialAssignment ? '反馈负责人' : '负责人';
  const directionLabel = adding || assigningTask ? '任务类型' : '初步方向';
  const canSave = disposition
    ? Boolean(task?.canChangeStatus && exited === restoring)
    : assigningTask
      ? Boolean(task?.canAssign)
      : assigning
        ? detail.canAssign
        : (task?.canReview ?? detail.canReview);
  const base = `/feedback/issues/${detail.issue.id}`;
  const taskBase = task ? `${base}/tasks/${task.id}` : base;
  const path = disposition
    ? taskBase + '/dispositions'
    : adding
      ? base + '/tasks'
      : assigning
        ? taskBase + '/assignments'
        : base + '/reviews' + (task ? `?task=${task.id}` : '');
  const authority =
    assigning || (disposition && detail.canAssign) ? 'feedback.assign' : 'feedback.process';
  const title = adding
    ? '新增关联任务'
    : disposition
      ? dispositionLabel
      : reassigning
        ? assigningTask
          ? replacing
            ? '安排剩余影响'
            : '重新分派任务'
          : '转派反馈'
        : assigning
          ? '分派反馈负责人'
          : '记录核查';
  const candidates = useQuery({
    queryKey: ['feedback-assignees', search],
    enabled: assigning && canSave,
    retry: false,
    queryFn: () =>
      api<Page<Candidate>>('/feedback/assignees?' + queryString({ keyword: search, pageSize: 30 })),
  });
  const options =
    candidates.data?.items
      .map((person) => ({
        value: person.id,
        label: `${person.displayName}（${person.username}）`,
      }))
      .filter(
        (option) => !reassigning || option.value !== (task?.assigneeId ?? detail.issue.assigneeId),
      ) ?? [];
  if (assignee && !options.some((option) => option.value === assignee.value)) {
    // 搜索其他人员时保留当前已选人员的显示名称。
    options.unshift(assignee);
  }

  useEffect(() => {
    // 核对步骤更换正文时，将键盘焦点移到实际的确认入口。
    if (preview) confirmButton.current?.focus({ preventScroll: true });
  }, [preview]);

  /**
   * 当前失败可修正，回包丢失复用原编号和原命令。
   */
  async function submit(fields: Fields) {
    if (inFlight.current || conflict || !canSave) return;
    const body = disposition
      ? {
          expectedVersion: version,
          status: restoring ? 'IN_PROGRESS' : fields.status,
          reason: fields.reason?.trim(),
          remainingImpact: restoring ? undefined : fields.remainingImpact?.trim(),
          remainingImpactCovered: !restoring && fields.remainingImpactCovered,
        }
      : assigning
        ? {
            expectedVersion: version,
            assigneeId: fields.assigneeId,
            direction: initialAssignment
              ? 'UNDETERMINED'
              : transferring
                ? detail.direction
                : replacing
                  ? task?.direction
                  : fields.direction,
            reason: initialAssignment
              ? '首次分派反馈负责人'
              : replacing
                ? '接续取消任务后仍须办理的影响'
                : fields.reason?.trim(),
          }
        : {
            expectedVersion: version,
            basis: fields.basis?.trim(),
            rootCause: fields.rootCause?.trim(),
          };
    inFlight.current = true;
    setBusy(true);
    setError(null);
    try {
      await send(path, body, authority);
      await refresh('saved');
      message.success(
        disposition
          ? restoring
            ? '任务已恢复'
            : '任务已退出'
          : assigning
            ? '已分派'
            : '已保存核查记录',
      );
      close();
    } catch (failure) {
      if (failure instanceof ApiError && failure.code === 409001) {
        // 不用新版本静默覆盖别人的核查或转派。
        setPreview(undefined);
        setConflict(true);
      } else if (failure instanceof ApiError) {
        setPreview(undefined);
        setError(applyFormError(form, failure));
      } else {
        setError(failure instanceof Error ? failure.message : '暂时无法核实提交结果');
      }
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  /**
   * 用户主动核对新版本后才能把原草稿用于新的提交。
   */
  async function rebase() {
    setBusy(true);
    setError(null);
    try {
      const current = await refresh();
      if (current) {
        setVersion(current.version);
        setConflict(false);
        reset();
      } else {
        setError('暂时无法读取当前事项');
      }
    } finally {
      setBusy(false);
    }
  }

  /**
   * 返回修改保留草稿和字段焦点，普通取消关闭当前操作。
   */
  function cancel() {
    if (busy) return;
    if (preview && !uncertain) {
      setPreview(undefined);
      requestAnimationFrame(() => form.scrollToField('assigneeId', { focus: true }));
    } else {
      close();
    }
  }

  /**
   * 已核对的草稿和待确认回执沿用原输入，编辑阶段先通过表单校验。
   */
  function confirm() {
    if (uncertain) void submit({});
    else if (preview) void submit(preview);
    else form.submit();
  }

  return (
    <Modal
      centered
      open
      width={560}
      rootClassName="feedback-dialog-root"
      className="operation-dialog feedback-reference-dialog"
      title={preview ? '核对分派' : title + (task ? ` · 任务 #${task.id}` : '')}
      closable={!busy}
      mask={{ closable: false }}
      onCancel={cancel}
      footer={[
        <Button key="cancel" onClick={cancel} disabled={busy}>
          {preview && !uncertain ? '返回修改' : '取消'}
        </Button>,
        <Button
          key="confirm"
          type="primary"
          ref={confirmButton}
          loading={busy}
          disabled={
            conflict ||
            !canSave ||
            (!uncertain &&
              ((transferring && !(transferAssignee && transferReason?.trim())) ||
                ((initialAssignment || replacing) && !transferAssignee)))
          }
          onClick={confirm}
        >
          {uncertain
            ? '核对并重试'
            : preview
              ? '确认分派'
              : transferring
                ? '确认转派'
                : replacing
                  ? '确认接续'
                  : initialAssignment
                    ? '确认分派'
                    : assigning
                      ? '核对分派'
                      : disposition
                        ? restoring
                          ? '恢复办理'
                          : guidedCancellation
                            ? '确认取消'
                            : '确认退出'
                        : '保存核查'}
        </Button>,
      ]}
    >
      {/* 冲突提示保留输入，直接反映这次未提交的原因。 */}
      {conflict && (
        <Alert
          className="form-alert"
          showIcon
          type="warning"
          title="事项已更新"
          description="读取当前事项后，可以保留草稿继续核对。"
          action={
            <Button size="small" loading={busy} onClick={() => void rebase()}>
              读取最新版本
            </Button>
          }
        />
      )}
      {!canSave && (
        <Alert className="form-alert" showIcon type="warning" title="当前已无权执行此操作" />
      )}
      {error && <Alert className="form-alert" showIcon type="error" title={error} />}
      {/* 核对确认沿用同一组已验证字段。 */}
      {preview && (
        <Descriptions
          column={1}
          size="small"
          items={[
            { key: 'issue', label: '事项编号', children: '#' + detail.issue.id },
            { key: 'owner', label: '负责人', children: assignee?.label ?? preview.assigneeId },
            {
              key: 'direction',
              label: directionLabel,
              children: preview.direction && directions[preview.direction],
            },
            {
              key: 'reason',
              label: reasonLabel,
              children: <span className="feedback-text">{preview.reason}</span>,
            },
          ]}
        />
      )}
      <Form<Fields>
        form={form}
        layout="vertical"
        hidden={Boolean(preview)}
        disabled={busy || uncertain || !canSave}
        scrollToFirstError={{ focus: true }}
        initialValues={{
          direction: task?.direction ?? (adding ? undefined : detail.direction),
          status: guidedCancellation ? 'CANCELLED' : 'NO_CHANGE',
          remainingImpact: guidedCancellation ? task?.scope : undefined,
        }}
        onFinish={(fields) => {
          // 整条反馈的转派沿用当前归因，在同一个弹窗确认新负责人。
          setError(null);
          if (assigning && !transferring && !initialAssignment && !replacing) setPreview(fields);
          else void submit(fields);
        }}
      >
        {/* 负责人候选受服务端过滤，转派时明确选择本次人员。 */}
        {assigning ? (
          <>
            {(initialAssignment || transferring) && (
              <>
                <div className="feedback-assignment-context">
                  <small>事项 #{detail.issue.id}</small>
                  <strong>
                    {(!detail.evidenceRestricted && detail.question?.question) ||
                      detail.issue.summary}
                  </strong>
                </div>
                {transferring && (
                  <>
                    <dl className="feedback-publication-facts">
                      <div>
                        <dt>当前反馈负责人</dt>
                        <dd>{detail.issue.assigneeName}</dd>
                      </div>
                    </dl>
                    <p className="feedback-assignment-note">
                      新负责人会接手续办，已办进度和协作任务保留。
                    </p>
                  </>
                )}
              </>
            )}
            {replacing && (
              <dl className="feedback-publication-facts">
                <div>
                  <dt>接续任务</dt>
                  <dd>任务 #{task?.id}</dd>
                </div>
                <div>
                  <dt>剩余影响</dt>
                  <dd className="feedback-text">{task?.remainingImpact ?? '影响正文受限'}</dd>
                </div>
              </dl>
            )}
            <div
              className={
                transferring || initialAssignment || replacing
                  ? undefined
                  : 'feedback-assignment-fields'
              }
            >
              {!transferring && !initialAssignment && !replacing && (
                <Form.Item
                  label={directionLabel}
                  name="direction"
                  rules={[{ required: true, message: `请选择${directionLabel}` }]}
                >
                  <Select
                    virtual={false}
                    disabled={assigningTask}
                    options={Object.entries(directions)
                      .filter(
                        ([value]) =>
                          !adding || ['KNOWLEDGE', 'TECHNICAL', 'SOURCE_DATA'].includes(value),
                      )
                      .map(([value, label]) => ({ value, label }))}
                  />
                </Form.Item>
              )}
              <Form.Item
                label={assigneeLabel}
                name="assigneeId"
                rules={[{ required: true, message: '请选择负责人' }]}
              >
                <Select
                  virtual={false}
                  showSearch={{
                    searchIcon: selectSearchIcon,
                    filterOption: false,
                    onSearch: setKeyword,
                  }}
                  options={options}
                  placeholder="搜索姓名或登录名"
                  loading={candidates.isFetching}
                  notFoundContent={
                    candidates.isError
                      ? '读取失败'
                      : candidates.isFetching
                        ? '读取中'
                        : '无匹配人员'
                  }
                  onChange={(value: string) =>
                    setAssignee(options.find((option) => option.value === value))
                  }
                />
              </Form.Item>
            </div>
            {candidates.isError && (
              <Button type="link" onClick={() => void candidates.refetch()}>
                重新读取负责人
              </Button>
            )}
            {!initialAssignment && !replacing && (
              <Form.Item
                label={reasonLabel}
                name="reason"
                rules={[{ required: true, whitespace: true, message: `请填写${reasonLabel}` }]}
              >
                <Input.TextArea rows={3} maxLength={1000} />
              </Form.Item>
            )}
          </>
        ) : disposition ? (
          <>
            {/* 任务退出影响结案资格，保留具体影响核对和处置依据。 */}
            <Alert
              className="form-alert"
              type="warning"
              showIcon
              title={restoring ? '恢复后需要重新处理和复验' : '退出会使已有复验失效'}
            />
            {guidedCancellation && (
              <Form.Item name="status" hidden>
                <Input />
              </Form.Item>
            )}
            {!restoring && !guidedCancellation && (
              <Form.Item label="退出类型" name="status">
                <Select
                  virtual={false}
                  options={[
                    { value: 'NO_CHANGE', label: '无需变更' },
                    { value: 'CANCELLED', label: '取消任务' },
                  ]}
                />
              </Form.Item>
            )}
            <Form.Item
              label={reasonLabel}
              name="reason"
              rules={[{ required: true, whitespace: true, message: `请填写${reasonLabel}` }]}
            >
              <Input.TextArea rows={3} maxLength={1000} />
            </Form.Item>
            {!restoring && (
              <>
                <Form.Item
                  label="剩余影响及安排"
                  name="remainingImpact"
                  rules={[{ required: true, whitespace: true, message: '请说明剩余影响及安排' }]}
                >
                  <Input.TextArea rows={2} maxLength={1000} />
                </Form.Item>
                <Form.Item
                  name="remainingImpactCovered"
                  valuePropName="checked"
                  rules={
                    guidedCancellation
                      ? []
                      : [
                          {
                            validator: async (_, value) => {
                              // 未覆盖影响需保留在办任务。
                              if (!value) throw new Error('请先确认没有未覆盖的影响');
                            },
                          },
                        ]
                  }
                >
                  <Checkbox>已确认没有未覆盖的影响</Checkbox>
                </Form.Item>
              </>
            )}
          </>
        ) : (
          <>
            <Form.Item label="核实根因" name="rootCause">
              <Input.TextArea rows={2} maxLength={500} placeholder="原因未明时可留空" />
            </Form.Item>
            <Form.Item
              label="核查依据"
              name="basis"
              rules={[{ required: true, whitespace: true, message: '请填写核查依据' }]}
            >
              <Input.TextArea rows={4} maxLength={1000} />
            </Form.Item>
          </>
        )}
      </Form>
    </Modal>
  );
}
