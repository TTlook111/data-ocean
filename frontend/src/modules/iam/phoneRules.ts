import type { FormRule } from 'antd';

/**
 * 新增、编辑人员和本人联系方式共用同一格式。手机号可清空，提交仍由各表单归一为 null。
 */
export const phoneFormat = {
  /**
   * 仅校验去掉首尾空白后的内容，不在用户输入时移动光标。
   */
  transform: (value?: string | null) => value?.trim(),
  // 大陆手机号可带 +86，其他国际号码连区号共 8 至 15 位数字，首位非零。
  pattern: /^(?:(?:\+86)?1[3-9][0-9]{9}|\+(?!86)[1-9][0-9]{7,14})$/,
  // 与 Java 预览和正式写入的字段提示一致。
  message: '请输入正确的手机号',
} satisfies FormRule;
