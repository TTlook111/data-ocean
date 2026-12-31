import { fireEvent, screen, waitFor } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { InitialPasswordPage } from '../../../src/modules/iam/LoginPage';

// 只检查受限会话的表单交互，不发起真实改密。
vi.mock('../../../src/shared/api', () => ({ api: vi.fn(), resetCsrf: vi.fn() }));

/**
 * 初始改密须拦截格式不符和过期的确认值，提交时保留人员版本。
 */
it('新密码变化后重新核对确认值，仅提交一致且格式有效的新密码', async () => {
  const done = vi.fn();
  renderPage(
    <InitialPasswordPage
      session={{
        userId: '7',
        username: 'fixture',
        displayName: '测试用户',
        version: 3,
        mustChangePassword: true,
        securityVersion: '1',
        permissionCodes: [],
      }}
      done={done}
      logout={vi.fn()}
    />,
    '/login',
    [],
  );

  // 两次输入相同仍须校验密码格式。
  const password = screen.getByLabelText('新密码');
  const confirmation = screen.getByLabelText('确认新密码');
  const submit = screen.getByRole('button', { name: '确认修改' });
  fireEvent.change(password, { target: { value: 'lettersOnly' } });
  fireEvent.change(confirmation, { target: { value: 'lettersOnly' } });
  fireEvent.click(submit);
  // 首次失败的校验和聚焦可能重建输入框，等待当前表单显示提示。
  await waitFor(() => expect(screen.getByText('密码需为 8–32 位，包含字母和数字')).toBeVisible());
  expect(api).not.toHaveBeenCalled();

  // 修正首项后，旧的确认内容不能通过。
  const sample = 'fixture7';
  fireEvent.change(screen.getByLabelText('新密码'), { target: { value: sample } });
  await waitFor(() => expect(screen.getByText('两次新密码不一致')).toBeVisible());
  expect(api).not.toHaveBeenCalled();

  // 两项匹配后按当前人员版本提交，成功后交由登录流程接管。
  fireEvent.change(screen.getByLabelText('确认新密码'), { target: { value: sample } });
  fireEvent.click(screen.getByRole('button', { name: '确认修改' }));
  await waitFor(() => expect(done).toHaveBeenCalledTimes(1));
  expect(api).toHaveBeenCalledTimes(1);
  expect(api).toHaveBeenCalledWith('/auth/password/initial', {
    method: 'POST',
    body: { newPassword: sample, confirmPassword: sample, expectedVersion: 3 },
  });
});
