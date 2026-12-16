import {
  ExportOutlined,
  EyeInvisibleOutlined,
  EyeOutlined,
  KeyOutlined,
  QuestionCircleOutlined,
} from '@ant-design/icons';
import { Alert, App, Button, Form, Input, Modal } from 'antd';
import { useRef, useState } from 'react';
import { api, resetCsrf } from '../../shared/api';
import type { Session } from '../../shared/contracts';
import { confirmPasswordRules, passwordFormat } from './passwordRules';
import styles from './LoginPage.module.css';
import { LoginSchool } from './LoginSchool';

/** 登录接口使用的凭据字段。 */
type Credentials = {
  /** 输入的登录名。 */
  username: string;
  /** 只提交给认证接口的密码。 */
  password: string;
};

/**
 * 两个登录前入口只展示部署方提供的公开服务台或邮箱，不带入表单内容。
 */
function LoginSupport() {
  const contact = import.meta.env.VITE_LOGIN_SUPPORT?.trim() ?? '';
  // 邮件只允许单个收件地址，避免把额外参数交给邮件客户端。
  if (/^[\w.+-]+@(?:[\w-]+\.)+[a-z]{2,}$/i.test(contact)) {
    return <a href={`mailto:${contact}`}>{contact}</a>;
  }

  // 未配置或地址无效时也要给出可执行的联系路径。
  const fallback = '需要协助时，请联系发放账号的部门。';
  if (!/^https:\/\/[^/\s]/i.test(contact)) return fallback;

  try {
    // 不接受在服务台地址中嵌入账号或密码的配置。
    const url = new URL(contact);
    if (url.username || url.password) return fallback;
    // 外部服务台在新标签页打开，登录页保留用户已输入的内容。
    return (
      <a href={url.href} target="_blank" rel="noopener noreferrer">
        前往服务台 <ExportOutlined aria-hidden />
      </a>
    );
  } catch {
    // 服务台配置错误不能影响登录。
    return fallback;
  }
}

/**
 * 登录只收集凭据，不读取或选择角色来模拟身份。
 */
export function LoginPage({
  done,
}: {
  /** 登录成功后重新获取本人资料和可用功能。 */
  done: () => Promise<unknown>;
}) {
  const [form] = Form.useForm<Credentials>();
  const submitting = useRef(false);

  const [busy, setBusy] = useState(false);

  const [error, setError] = useState<string | null>(null);

  const [passwordVisible, setPasswordVisible] = useState(false);

  // 入口决定说明内容，关闭时交由弹窗恢复原按钮焦点。
  const [help, setHelp] = useState<'登录帮助' | '忘记密码' | null>(null);

  const hasPassword = Boolean(Form.useWatch('password', form));
  const showPassword = hasPassword && passwordVisible;

  /**
   * 成功后轮换 CSRF 并读取服务端当前身份，失败保留登录名。
   */
  async function login(values: Credentials) {
    // 在按钮加载状态提交到 DOM 前，也阻止重复认证请求。
    if (submitting.current) return;
    submitting.current = true;
    setBusy(true);
    setError(null);
    try {
      await api('/auth/login', { method: 'POST', body: values });
      resetCsrf();
      await done();
    } catch (failure) {
      // 界面只显示认证接口提供的错误信息。
      setError(failure instanceof Error ? failure.message : '登录未完成');
    } finally {
      // 登录接口失败后可以继续修正并重试。
      submitting.current = false;
      setBusy(false);
    }
  }

  /**
   * 用户修正凭据后收起接口错误，清空密码时恢复掩码状态。
   */
  function updateCredentials(changed: Partial<Credentials>) {
    setError(null);
    if (changed.password === '') setPasswordVisible(false);
  }

  return (
    <main className={styles.layout}>
      {/* 表单在键盘顺序中优先，待核验前只提交凭据。 */}
      <section className={styles.panel} aria-labelledby="login-title">
        <Form
          className={styles.form}
          name="login"
          form={form}
          layout="vertical"
          requiredMark={false}
          onFinish={login}
          onValuesChange={updateCredentials}
          scrollToFirstError={{ focus: true }}
        >
          <h1 id="login-title">登录</h1>
          {/* 登录表单默认留空，凭据由本人输入或由浏览器密码管理器提供。 */}
          <Form.Item
            className={styles.field}
            name="username"
            label="登录名"
            rules={[{ required: true, message: '请输入登录名' }]}
          >
            <Input
              placeholder="请输入登录名"
              autoComplete="username"
              autoFocus
              maxLength={80}
              readOnly={busy}
            />
          </Form.Item>
          <Form.Item
            className={styles.field}
            name="password"
            label="密码"
            rules={[{ required: true, message: '请输入密码' }]}
          >
            <Input
              classNames={{ root: styles.passwordControl }}
              type={showPassword ? 'text' : 'password'}
              placeholder="请输入密码"
              autoComplete="current-password"
              maxLength={32}
              readOnly={busy}
              suffix={
                <Button
                  type="text"
                  size="small"
                  htmlType="button"
                  className={styles.reveal}
                  aria-label={showPassword ? '隐藏密码' : '显示密码'}
                  icon={
                    showPassword ? (
                      <EyeInvisibleOutlined aria-hidden />
                    ) : (
                      <EyeOutlined aria-hidden />
                    )
                  }
                  disabled={!hasPassword}
                  onClick={() => setPasswordVisible(!showPassword)}
                />
              }
            />
          </Form.Item>
          {/* 两个说明入口都不触发表单提交。 */}
          <div className={styles.actions}>
            <Button
              type="link"
              htmlType="button"
              icon={<QuestionCircleOutlined aria-hidden />}
              onClick={() => setHelp('登录帮助')}
            >
              登录帮助
            </Button>
            <Button type="link" htmlType="button" onClick={() => setHelp('忘记密码')}>
              忘记密码
            </Button>
          </div>
          <Button className={styles.submit} htmlType="submit" type="primary" block loading={busy}>
            {busy ? '正在登录…' : '登录'}
          </Button>
          <div className={styles.feedback}>
            {error && <Alert type="error" title={error} showIcon />}
          </div>
        </Form>
      </section>

      {/* 左侧水面不参与凭据提交。 */}
      <LoginSchool />

      {/* 复用组件的键盘关闭、焦点约束和返回，再使用确认版式。 */}
      <Modal
        centered
        width={376}
        open={help !== null}
        mask={{ closable: false }}
        rootClassName={styles.recovery}
        styles={{
          // 由弹窗统一承接内距，分区不重复叠加后台表单的留白。
          container: { padding: 24 },
          header: { padding: 0, marginBottom: 14, border: 0, background: 'transparent' },
          body: { padding: 0 },
          footer: { padding: 0, marginTop: 18, border: 0, background: 'transparent' },
          close: { top: 24, insetInlineEnd: 24 },
          // 浅色遮罩弱化背景，同时保留水面轮廓。
          mask: { background: '#243b552e', backdropFilter: 'blur(2px)' },
        }}
        onCancel={() => setHelp(null)}
        onOk={() => setHelp(null)}
        okText="知道了"
        okButtonProps={{ style: { minWidth: 82, height: 36 } }}
        footer={(_, { OkBtn }) => <OkBtn />}
        title={
          <span className={styles.recoveryHeading}>
            <span className={styles.recoveryIcon}>
              {help === '忘记密码' ? (
                <KeyOutlined aria-hidden />
              ) : (
                <QuestionCircleOutlined aria-hidden />
              )}
            </span>
            {help}
          </span>
        }
      >
        {/* 账号重置仍由管理员核实身份后办理。 */}
        <p className={styles.recoveryCopy}>
          {help === '忘记密码' ? (
            <>
              管理员核实身份后可为你重置密码。
              <br />
              重置后首次登录需设置新密码。
            </>
          ) : (
            <>
              请使用所在组织分配的登录名和密码。
              <br />
              登录名区分大小写。
            </>
          )}
        </p>
        {/* 两种说明提供同一联系入口。 */}
        <p className={styles.support}>
          <LoginSupport />
        </p>
      </Modal>
    </main>
  );
}

/**
 * 首次或重置后仅开放必要改密，完成后必须重新登录。
 */
export function InitialPasswordPage({
  session,
  done,
  logout,
}: {
  /** 仅获准完成必要改密的会话。 */
  session: Session;
  /** 改密成功后重新读取身份。 */
  done: () => Promise<unknown>;
  /** 放弃本次改密并返回登录页。 */
  logout: () => Promise<unknown>;
}) {
  const [busy, setBusy] = useState(false);

  const [error, setError] = useState<string | null>(null);

  const { message } = App.useApp();

  /**
   * 受限会话带当前人员版本提交，成功后清除旧认证显示。
   */
  async function submit(values: {
    /** 本次设置的新密码，仅提交至改密接口。 */
    newPassword: string;
    /** 用于核对两次输入的一致性。 */
    confirmPassword: string;
  }) {
    setBusy(true);
    try {
      await api('/auth/password/initial', {
        method: 'POST',
        body: { ...values, expectedVersion: session.version },
      });
      resetCsrf();
      message.success('密码已更新，请重新登录');
      await done();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '改密未完成');
    } finally {
      setBusy(false);
    }
  }

  // 必要改密界面不渲染业务菜单或旧权限缓存。
  return (
    <div className="login-shell">
      <header className="login-brand">
        <img src="/dataocean-mark.png" alt="" />
        <strong>DataOcean</strong>
      </header>
      <main className="login-page">
        <section className="login-card">
          <h1>设置新密码</h1>
          <p className="login-note">首次登录或密码重置后，请修改初始密码。</p>
          <p className="login-name">
            登录名 <strong>{session.username}</strong>
          </p>
          {error && <Alert type="error" title={error} showIcon className="form-alert" />}
          <Form
            name="initial-password"
            layout="vertical"
            onFinish={submit}
            onValuesChange={() => setError(null)}
            scrollToFirstError={{ focus: true }}
          >
            <Form.Item
              name="newPassword"
              label="新密码"
              rules={[{ required: true, message: '请输入新密码' }, passwordFormat]}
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
            <Button htmlType="submit" type="primary" loading={busy} block>
              确认修改
            </Button>
            <Button type="link" className="return-login" onClick={logout}>
              返回登录
            </Button>
          </Form>
        </section>
      </main>
    </div>
  );
}
