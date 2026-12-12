import type { FormRule } from 'antd';

/**
 * 创建、重置与本人改密沿用同一格式。必填提示和原密码核对由各操作保留。
 */
export const passwordFormat = {
  pattern: /^(?=.*[A-Za-z])(?=.*[0-9]).{8,32}$/u,
  message: '密码需为 8–32 位，包含字母和数字',
} satisfies FormRule;

/**
 * 首次改密和本人改密均在新密码变化时重新核对确认值。
 */
export const confirmPasswordRules: FormRule[] = [
  { required: true, message: '请再次输入新密码' },
  ({ getFieldValue }) => ({
    /**
     * 每次读取当前表单的值，避免沿用上次验证时的密码。
     */
    validator(_, value) {
      return value === getFieldValue('newPassword')
        ? Promise.resolve()
        : Promise.reject(new Error('两次新密码不一致'));
    },
  }),
];
