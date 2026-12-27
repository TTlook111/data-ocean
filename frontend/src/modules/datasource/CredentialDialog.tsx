import { Alert, Button, Descriptions, Form, Input, Modal, Space } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { useAppFeedback } from '../../shared/controlAccessibility';
import { api } from '../../shared/api';
import { pollingRead } from '../../shared/polling';
import { ReadState, Status } from '../../shared/Records';
import { ReviewDialog } from '../../shared/ReviewDialog';
import type { ReviewSubmission } from '../../shared/ReviewDialog';
import type { Preview } from '../../shared/contracts';
import { DatasourceStatus } from './Presentation';
import type { ConnectionCheck, CredentialChange, SourceDetail } from './types';

/**
 * 凭据更换只采集需要测试的账号和密码。
 */
interface ReplacementValues {
  /**
   * 更换后使用的专用只读账号。
   */
  account: string;
  /**
   * 新凭据仅在本次表单提交中使用。
   */
  password: string;
}

/**
 * 更换凭据使用独立操作回执，避免把接收请求显示为已经切换。
 */
export function CredentialDialog({
  source,
  close,
}: {
  /** 当前需要替换凭据的数据源。 */
  source: SourceDetail;
  /** 退出本次替换。 */
  close: () => void;
}) {
  const [form] = Form.useForm<ReplacementValues>();
  const [check, setCheck] = useState<ConnectionCheck | null>(null);
  const [review, setReview] = useState<ReviewSubmission | null>(null);
  const [command, setCommand] = useState<string | null>(null);
  const [pendingAction, setPendingAction] = useState<'test' | 'preview' | null>(null);
  const busy = pendingAction !== null;
  const { message } = useAppFeedback();
  const path = '/datasources/' + source.source.id;
  // 再次打开时通过来源保存的操作编号继续核实，不能让另一次输入覆盖待处理操作。
  const pending = source.pendingCredentialChangeId;
  const tracking = Boolean(command || pending);
  const receipt = command ? 'by-command/' + command : pending;
  const result = useQuery({
    queryKey: ['credential-change', source.source.id, receipt],
    queryFn: pollingRead<CredentialChange>(path + '/credential-changes/' + receipt),
    enabled: tracking,
    /**
     * 只轮询已经确认的等待状态，读取失败或失权后停止自动访问。
     */
    refetchInterval: ({ state }) =>
      !state.error && state.data?.state === 'PENDING_STOP' ? 1200 : false,
  });

  /**
   * 新凭据测试时维持同一个数据库及所选 Schema。
   */
  async function test() {
    if (busy) return;
    // 新一轮测试失败时不能继续沿用旧的通过结论。
    setPendingAction('test');
    setCheck(null);
    try {
      // 连接测试绑定当前配置版本，服务端按该版本拒绝过期输入。
      const { account, password } = await form.validateFields();
      setCheck(
        await api<ConnectionCheck>(path + '/connection-checks', {
          method: 'POST',
          command: crypto.randomUUID(),
          body: {
            configuration: { ...source.configuration, account },
            password,
            runtimePolicy: source.runtimePolicy,
            expectedVersion: source.source.version,
          },
        }),
      );
    } catch (failure) {
      // 表单校验由控件定位，接口错误沿用统一反馈。
      if (failure instanceof Error) message.error(failure.message);
    } finally {
      // 测试结束才允许再次录入。
      setPendingAction(null);
    }
  }

  /**
   * 同一确认同时绑定新测试和当时受影响的原任务。
   */
  async function prepare() {
    if (busy || !check?.canEnable) return;
    setPendingAction('preview');
    try {
      // 在预览完成前固定表单值，防止新输入沿用旧测试。
      const { account, password } = await form.validateFields();
      const proposal = { account, checkId: check.checkId, credentialProvided: true };
      const expectedVersion = source.source.version;
      const preview = await api<Preview>(path + '/impact-preview', {
        method: 'POST',
        body: { action: 'REPLACE_CREDENTIAL', expectedVersion, proposal },
      });
      setReview({
        title: '核对凭据更换',
        preview,
        path: path + '/credential-changes',
        method: 'POST',
        operation: 'sources.edit',
        body: { expectedVersion, proposal, password },
        confirmText: '确认更换',
        /**
         * 提交后按原命令核实状态，不再保留输入或可重复使用的测试回执。
         */
        done: (_, originalCommand) => {
          form.resetFields();
          setCheck(null);
          setReview(null);
          setCommand(originalCommand ?? null);
        },
      });
    } catch (failure) {
      // 保留已测试的输入以便重新核对。
      if (failure instanceof Error) message.error(failure.message);
    } finally {
      // 预览失败或退出核对后允许继续操作。
      setPendingAction(null);
    }
  }

  return (
    <>
      <Modal
        centered
        open={!review}
        title={'更换凭据 · ' + source.source.name}
        onCancel={close}
        width={640}
        footer={
          tracking ? (
            <Button onClick={close}>关闭</Button>
          ) : (
            <Space>
              <Button onClick={close}>取消</Button>
              <Button
                loading={pendingAction === 'test'}
                disabled={busy}
                onClick={() => void test()}
              >
                {check ? '重新测试' : '测试新凭据'}
              </Button>
              <Button
                type="primary"
                loading={pendingAction === 'preview'}
                disabled={busy || !check?.canEnable}
                onClick={() => void prepare()}
              >
                核对更换
              </Button>
            </Space>
          )
        }
      >
        {/* 实际处理状态替代凭据输入，等待时仍然允许关闭并保留后台操作。 */}
        {tracking ? (
          <ReadState
            error={result.error}
            loading={result.isPending}
            loadingText="正在读取回执"
            retry={() => void result.refetch()}
          >
            {/* 只展示读取成功的回执，避免失权后仍显示缓存中的任务信息。 */}
            <Descriptions
              column={1}
              items={[
                {
                  key: 'state',
                  label: '更换状态',
                  children:
                    result.data?.state === 'FAILED' ? (
                      <Status value="FAILED" label="更换失败" />
                    ) : result.data ? (
                      <DatasourceStatus value={result.data.state} />
                    ) : null,
                },
                ...(result.data?.blockingTaskId
                  ? [{ key: 'task', label: '原采集任务', children: result.data.blockingTaskId }]
                  : []),
                ...(result.data?.message
                  ? [{ key: 'message', label: '说明', children: result.data.message }]
                  : []),
              ]}
            />
          </ReadState>
        ) : (
          <Form
            form={form}
            disabled={busy}
            layout="vertical"
            initialValues={{ account: source.configuration.account }}
            onValuesChange={() => setCheck(null)}
          >
            <Form.Item name="account" label="数据库只读账号" rules={[{ required: true }]}>
              <Input maxLength={160} />
            </Form.Item>
            <Form.Item name="password" label="数据库密码" rules={[{ required: true }]}>
              <Input.Password autoComplete="new-password" maxLength={1024} />
            </Form.Item>
            {check && !check.canEnable && (
              <Alert
                type="error"
                showIcon
                message={
                  check.items.find((item) => item.status === 'FAIL')?.message ??
                  '测试未达到更换条件'
                }
              />
            )}
            {check?.canEnable && <Alert type="success" showIcon message="新凭据测试通过" />}
          </Form>
        )}
      </Modal>
      {review && <ReviewDialog submission={review} close={() => setReview(null)} />}
    </>
  );
}
