import type { ModalFuncProps } from 'antd';

/**
 * 统一未保存提示的视觉层级，默认聚焦保留草稿的动作。
 */
export const discardChangesOptions: ModalFuncProps = {
  // 使用共用的紧凑确认样式，按钮语义仍由未保存提示决定。
  className: 'app-confirm-dialog',
  // 在当前任务上方居中提示。
  centered: true,
  // 留出单行标题和按钮的空间，组件按视口收缩。
  width: 400,
  // Esc 等同于继续编辑。
  keyboard: true,
  // 标明确认的原因。
  title: '有未保存的修改',
  // 提示明确放弃的后果。
  content: '放弃后，本次修改将丢失。',
  // 保留修改并回到编辑。
  cancelText: '继续编辑',
  // 安全动作采用主操作样式。
  cancelButtonProps: { type: 'primary' },
  // 明确放弃本次修改。
  okText: '放弃修改',
  // 放弃操作使用描边按钮。
  okType: 'default',
  // 危险动作沿用应用风险色。
  okButtonProps: { danger: true },
  // 回车默认保留草稿。
  focusable: { autoFocusButton: 'cancel' },
};

/**
 * 编辑页面有离开动作时，补全放弃修改后的去向。
 */
export const leaveUnsavedChangesOptions: ModalFuncProps = {
  ...discardChangesOptions,
  // 补充离开编辑页的动作后果。
  content: '离开后，本次修改将丢失。',
  // 在按钮上同时说明放弃和离开。
  okText: '放弃修改并离开',
};
