import { EditOutlined, LockOutlined, MailOutlined, MobileOutlined } from '@ant-design/icons';
import { Alert, Avatar, Button, Form, Input, Modal, Space, Tag } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, useRef, useState } from 'react';
import { useBlocker } from 'react-router';
import { useAppFeedback } from '../../shared/controlAccessibility';
import { api, ApiError, mutation, resetCsrf } from '../../shared/api';
import { avatarInitial } from '../../shared/avatarInitial';
import { discardChangesOptions } from '../../shared/discardChangesDialog';
import { ReadFailure, ReadState, Status } from '../../shared/Records';
import { confirmPasswordRules, passwordFormat } from './passwordRules';
import { phoneFormat } from './phoneRules';
import type { Person } from './types';
import styles from './AccountPage.module.css';

/**
 * 名片顶部的静态波纹按线序逐渐展开淡出，避免表单输入时重复生成。
 */
const waves = Array.from({ length: 32 }, (_, i) => (
  <path
    key={i}
    opacity={0.38 - i * 0.01}
    d={`M0 ${16 + i * 3} C${93 - i} ${52 - i}, ${116 + i} ${125 - i * 2}, 220 ${50 + i * 2.5}
        S${340 + i} ${113 + i}, 432 ${35 + i * 3}`}
  />
));

/**
 * 账号页与编辑器共用的登录状态刷新入口。
 */
type AccountPageProps = {
  /** 改密或会话失效后重新核实登录状态。 */
  expired: () => Promise<unknown>;
};

/**
 * 仅网络和服务暂时异常时允许保留编辑状态。首次读取失败、失权或换人时销毁原表单。
 */
export function AccountPage({ expired }: AccountPageProps) {
  const record = useQuery({ queryKey: ['account'], queryFn: () => api<Person>('/account') });
  // 身份失效、权限撤回或本人资料不可见时，不允许复用缓存中的表单。
  const accessLost =
    record.error instanceof ApiError &&
    [401, 403, 404].includes(Math.floor(record.error.code / 1000));

  // 版本变化不能重置草稿，只有人员身份变化才重建名片与编辑器。
  return (
    <ReadState
      error={record.isRefetchError && !accessLost ? null : record.error}
      retry={record.refetch}
      loading={record.isPending}
    >
      {record.data && (
        <AccountDetails
          key={record.data.id}
          person={record.data}
          expired={expired}
          refreshError={record.error}
          retry={() => record.refetch({ cancelRefetch: false })}
        />
      )}
    </ReadState>
  );
}

/**
 * 名片和编辑器共用本人的读取结果，编辑期间以打开时的资料版本为准。
 */
function AccountDetails({
  person,
  expired,
  refreshError,
  retry,
}: AccountPageProps & {
  /** 最近一次成功读取的本人资料。 */
  person: Person;
  /** 后台重读的临时故障，不能用旧资料冒充最新结果。 */
  refreshError: Error | null;
  /** 仅重读资料，不重放提交。 */
  retry: () => void;
}) {
  const [mode, setMode] = useState<'contact' | 'password' | null>(null);

  const [form] = Form.useForm();

  const [busy, setBusy] = useState(false);

  const [error, setError] = useState<string | null>(null);

  const [command, setCommand] = useState('');

  const { message, modal } = useAppFeedback();
  const [closing, setClosing] = useState(false);

  const cache = useQueryClient();

  const values = Form.useWatch((value) => value, { form, preserve: true });

  const initialContact = useRef({ phone: '', email: '' });

  /**
   * 打开时固定资料修订，后台查询刷新不能替旧草稿接受新的并发版本。
   */
  const editorVersion = useRef(0);

  /**
   * 保存按钮和两种离开方式均按提交时的去空格规则比较，密码不参与草稿判断。
   */
  function contactChanged(current: { phone?: string; email?: string } | undefined) {
    return (
      mode === 'contact' &&
      ((current?.phone?.trim() ?? '') !== initialContact.current.phone ||
        (current?.email?.trim() ?? '') !== initialContact.current.email)
    );
  }

  // 在后退或切页当下读取表单，避免遗漏尚未触发重渲染的最后一次输入。
  const blocker = useBlocker(
    () => mode === 'contact' && (busy || contactChanged(form.getFieldsValue())),
  );

  /**
   * 密码关闭即清空，联系方式存在实际改动时先确认放弃。
   */
  const closeEditor = useCallback(() => {
    form.resetFields();
    setMode(null);
    setError(null);
    setClosing(false);
  }, [form]);

  /**
   * 未修改时直接关闭，实际改动与路由离开共用一个确认框。
   */
  function requestClose() {
    if (busy) return;
    if (contactChanged(form.getFieldsValue())) setClosing(true);
    else closeEditor();
  }

  useEffect(() => {
    // 保存中保持当前编辑器，等待接口给出明确结果。
    if (busy && blocker.state === 'blocked') {
      blocker.reset();
      return;
    }
    if (!closing && blocker.state !== 'blocked') return;
    const dialog = modal.confirm({
      ...discardChangesOptions,
      onCancel: () => {
        // 取消历史导航后仍停留在当前表单，保留原输入。
        setClosing(false);
        blocker.reset?.();
      },
      onOk: () => {
        // 只有导航触发的放弃才继续原跳转，普通取消仅收起编辑器。
        setClosing(false);
        if (blocker.state === 'blocked') blocker.proceed();
        else closeEditor();
      },
    });
    return () => dialog.destroy();
  }, [blocker, busy, closing, closeEditor, modal]);

  /**
   * 每次进入编辑都从当前事实填充，取消不落库。
   */
  function open(next: 'contact' | 'password') {
    setMode(next);
    setError(null);
    setCommand(crypto.randomUUID());
    editorVersion.current = person.version;
    form.resetFields();
    if (next === 'contact') {
      initialContact.current = {
        phone: person.phone?.trim() ?? '',
        email: person.email?.trim() ?? '',
      };
    }
  }

  /**
   * 本人联系方式与改密分别调用专属契约，未知管理字段不会被提交。
   */
  async function save(values: Record<string, string>) {
    if (busy || refreshError) return;
    setBusy(true);
    try {
      if (mode === 'contact') {
        await mutation(
          '/account/contact',
          'PUT',
          {
            expectedVersion: editorVersion.current,
            phone: values.phone?.trim() || null,
            email: values.email?.trim() || null,
          },
          'account.contact',
          command,
        );
        await cache.invalidateQueries();
        closeEditor();
        message.success('联系方式已保存');
      } else {
        await api('/account/password', {
          method: 'POST',
          body: { ...values, expectedVersion: editorVersion.current },
        });
        resetCsrf();
        closeEditor();
        message.success('密码已更新，请重新登录');
        await expired();
      }
    } catch (failure) {
      // 服务端字段错误与密码拒绝回到对应输入，不用顶部提示替代就近校验。
      const fields = failure instanceof ApiError ? failure.fields : [];
      const passwordField =
        failure instanceof Error && /原密码/.test(failure.message)
          ? 'currentPassword'
          : failure instanceof Error && /新密码/.test(failure.message)
            ? 'newPassword'
            : null;
      if (fields.length || passwordField) {
        const errors = fields.length
          ? fields
          : [{ field: passwordField!, message: (failure as Error).message }];
        form.setFields(errors.map((item) => ({ name: item.field, errors: [item.message] })));
        form.scrollToField(errors[0].field, { focus: true });
      } else setError(failure instanceof Error ? failure.message : '操作未完成');
    } finally {
      setBusy(false);
    }
  }

  // 没有打开的编辑器时，按页面统一失败态提供重试，不展示过期名片。
  if (refreshError && !mode) {
    return <ReadFailure error={refreshError} retry={retry} />;
  }

  return (
    <>
      <section className={styles.account} aria-label="账号信息">
        {/* 只读名片沿用顶栏的姓名首字和统一账号状态。 */}
        <section className={`panel ${styles.profile}`} aria-label="基本信息">
          <svg
            className={styles.waves}
            viewBox="0 0 432 144"
            preserveAspectRatio="none"
            aria-hidden="true"
          >
            {waves}
          </svg>
          <Avatar className={styles.avatar} size={96} style={{ fontSize: 40 }} aria-hidden="true">
            {avatarInitial(person.displayName)}
          </Avatar>
          <div className={styles.name}>
            <h2>{person.displayName}</h2>
            <Status value={person.displayStatus} />
          </div>
          <p className="muted">登录名 {person.username}</p>

          {/* 组织归属与角色展示完整名称，允许多个角色换行。 */}
          <dl className={styles.organization}>
            <dt>主部门</dt>
            <dd>{person.primaryDepartment?.name ?? '—'}</dd>
            <dt>兼任部门</dt>
            <dd>
              {person.secondaryDepartments.map((item) => item.name).join('、') || '无兼任部门'}
            </dd>
            <dt>个人角色</dt>
            <dd className={styles.roles}>
              {person.roles.length
                ? person.roles.map((role) => <Tag key={role.id}>{role.name}</Tag>)
                : '未分配角色'}
            </dd>
          </dl>
        </section>

        {/* 两项设置独立排布，不随多角色名片一起拉长。 */}
        <div className={styles.actions}>
          {/* 手机号与邮箱共用一个编辑入口，缺失时仍保留字段位置。 */}
          <section className={`panel ${styles.settings}`} aria-label="联系方式">
            <header>
              <h2>联系方式</h2>
              <Button
                type="link"
                icon={<EditOutlined aria-hidden="true" />}
                onClick={() => open('contact')}
              >
                编辑联系方式
              </Button>
            </header>
            <dl>
              <div>
                <dt>
                  <MobileOutlined aria-hidden="true" />
                  手机号
                </dt>
                <dd className={person.phone ? undefined : 'muted'}>{person.phone || '未填写'}</dd>
              </div>
              <div>
                <dt>
                  <MailOutlined aria-hidden="true" />
                  邮箱
                </dt>
                <dd className={person.email ? undefined : 'muted'}>{person.email || '未填写'}</dd>
              </div>
            </dl>
          </section>

          {/* 改密入口与密码状态同行，沿用原有的重新登录流程。 */}
          <section className={`panel ${styles.settings}`} aria-label="账号安全">
            <header>
              <h2>账号安全</h2>
            </header>
            <dl>
              <div>
                <dt>
                  <LockOutlined aria-hidden="true" />
                  登录密码
                </dt>
                <dd className="muted">已设置</dd>
                <dd>
                  <Button type="link" onClick={() => open('password')}>
                    修改密码
                  </Button>
                </dd>
              </div>
            </dl>
          </section>
        </div>
      </section>
      <Modal
        centered
        width={440}
        open={mode !== null}
        title={mode === 'contact' ? '编辑联系方式' : '修改密码'}
        onCancel={requestClose}
        closable={!busy}
        destroyOnHidden
        footer={
          <Space>
            <Button disabled={busy} onClick={requestClose}>
              取消
            </Button>
            <Button
              type="primary"
              loading={busy}
              disabled={!!refreshError || (mode === 'contact' && !contactChanged(values))}
              onClick={() => form.submit()}
            >
              {mode === 'contact' ? '保存' : '确认修改'}
            </Button>
          </Space>
        }
      >
        {/* 读取失败时保留已挂载的表单，用户可原位重试或按原规则取消。 */}
        {refreshError && (
          <Alert
            type="warning"
            title="账号资料刷新失败"
            showIcon
            className="form-alert"
            action={
              <Button size="small" onClick={retry}>
                重新加载
              </Button>
            }
          />
        )}
        {error && <Alert type="error" title={error} showIcon className="form-alert" />}
        <Form
          name="account-editor"
          key={command}
          form={form}
          layout="vertical"
          initialValues={mode === 'contact' ? initialContact.current : {}}
          preserve={false}
          onFinish={save}
          onValuesChange={() => setError(null)}
          scrollToFirstError={{ focus: true }}
        >
          {mode === 'contact' ? (
            <>
              {/* 本人修改和清空手机号沿用人员管理的校验规则。 */}
              <Form.Item name="phone" label="手机号" rules={[phoneFormat]}>
                <Input autoComplete="tel" />
              </Form.Item>
              <Form.Item
                name="email"
                label="邮箱"
                rules={[{ type: 'email', message: '邮箱格式不正确' }, { max: 254 }]}
              >
                <Input autoComplete="email" />
              </Form.Item>
            </>
          ) : mode === 'password' ? (
            <>
              <Form.Item
                name="currentPassword"
                label="原密码"
                rules={[{ required: true, message: '请输入原密码' }]}
              >
                <Input.Password autoComplete="current-password" />
              </Form.Item>
              <Form.Item
                name="newPassword"
                label="新密码"
                dependencies={['currentPassword']}
                rules={[
                  { required: true, message: '请输入新密码' },
                  passwordFormat,
                  ({ getFieldValue }) => ({
                    /**
                     * 已登录人员修改密码时还需排除原密码，空值交给必填规则。
                     */
                    validator(_, value) {
                      return !value || value !== getFieldValue('currentPassword')
                        ? Promise.resolve()
                        : Promise.reject(new Error('新密码不能与原密码相同'));
                    },
                  }),
                ]}
              >
                <Input.Password autoComplete="new-password" />
              </Form.Item>
              <Form.Item
                name="confirmPassword"
                label="确认新密码"
                dependencies={['newPassword']}
                rules={confirmPasswordRules}
              >
                <Input.Password autoComplete="new-password" />
              </Form.Item>
            </>
          ) : null}
        </Form>
      </Modal>
    </>
  );
}
