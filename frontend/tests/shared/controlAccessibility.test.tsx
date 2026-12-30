import { Drawer, Input, InputNumber, Modal, Pagination, Select, Steps } from 'antd';
import { fireEvent, screen, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { QueryDateRange } from '../../src/shared/QueryDateRange';
import {
  inputClear,
  numberControls,
  renderPageItem,
  renderStepIcon,
  selectSearchIcon,
  useAppFeedback,
} from '../../src/shared/controlAccessibility';
import { renderPage } from '../helpers/renderPage';

/**
 * 弹窗关闭和数字步进按钮不能以默认图标名代替实际动作。
 */
it('弹窗和步进按钮使用中文，键盘步进及禁用状态保持有效', async () => {
  const cancel = vi.fn();
  renderPage(
    <Modal open title="编辑模型" onCancel={cancel} closable footer={null}>
      {/* 使用正式模型编辑器相同的数值范围和操作控件。 */}
      <InputNumber
        controls={numberControls}
        aria-label="调用超时"
        defaultValue={119}
        min={1}
        max={120}
      />
      <Input.Password aria-label="访问凭据" />
    </Modal>,
    '/models',
    [],
  );
  const dialog = within(await screen.findByRole('dialog'));
  const input = dialog.getByRole('spinbutton', { name: '调用超时' });
  const up = dialog.getByRole('button', { name: '增加数值' });
  const down = dialog.getByRole('button', { name: '减少数值' });
  fireEvent.keyDown(input, { key: 'ArrowUp', keyCode: 38 });
  expect(input).toHaveAttribute('aria-valuenow', '120');
  expect(up).toHaveAttribute('aria-disabled', 'true');
  expect(down).toHaveAttribute('aria-disabled', 'false');
  expect(dialog.queryByRole('img')).toBeNull();
  fireEvent.click(dialog.getByRole('button', { name: '关闭' }));
  expect(cancel).toHaveBeenCalledTimes(1);
});

/**
 * 抽屉调整关闭入口的位置后仍使用公共的中文名称。
 */
it('抽屉末端的关闭按钮使用中文', async () => {
  const close = vi.fn();
  renderPage(
    <Drawer open title="人员详情" closable={{ placement: 'end' }} onClose={close} />,
    '/iam/users',
    [],
  );
  const drawer = within(await screen.findByRole('dialog', { name: '人员详情' }));
  expect(drawer.queryByRole('img')).toBeNull();
  fireEvent.click(drawer.getByRole('button', { name: '关闭' }));
  expect(close).toHaveBeenCalledTimes(1);
});

/**
 * 关闭入口可以被业务状态临时禁止，公共配置不能强行打开它。
 */
it('提交中的弹窗不新增关闭入口', async () => {
  renderPage(<Modal open title="提交中" closable={false} footer={null} />, '/models', []);
  const modal = within(await screen.findByRole('dialog', { name: '提交中' }));
  expect(modal.queryByRole('button')).toBeNull();
});

/**
 * 清空、搜索和翻页按钮有独立名称，输入框和下拉箭头不再有额外的英文图标。
 */
it('查询和分页使用中文操作名且仍能清空和翻页', () => {
  const change = vi.fn();
  renderPage(
    <>
      <Input.Search aria-label="角色名称" defaultValue="审批" allowClear={inputClear} />
      <Select aria-label="部门" showSearch={{ searchIcon: selectSearchIcon }} />
      <Pagination
        current={1}
        pageSize={10}
        total={120}
        showSizeChanger={false}
        itemRender={renderPageItem}
        onChange={change}
      />
    </>,
    '/iam/roles',
    [],
  );
  expect(screen.getByRole('button', { name: '搜索' })).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '清空输入' }));
  expect(screen.getByRole('searchbox', { name: '角色名称' })).toHaveValue('');
  expect(screen.getByRole('button', { name: '上一页' })).toBeDisabled();
  fireEvent.click(screen.getByRole('button', { name: '下一页' }));
  expect(change).toHaveBeenCalledWith(2, 10);
  expect(screen.queryByRole('img')).toBeNull();
});

/**
 * 有值的下拉框需要可操作的清空按钮。键盘点击与鼠标按下走同一个变更回调。
 */
it.each(['键盘', '鼠标'])('%s清空选择只触发一次变更', (method) => {
  const change = vi.fn();
  renderPage(
    <Select
      aria-label="状态"
      allowClear
      defaultValue="正常"
      options={[{ value: '正常' }]}
      onChange={change}
    />,
    '/iam/users',
    [],
  );
  const clear = screen.getByRole('button', { name: '清空选择' });
  if (method === '鼠标') {
    // 鼠标在按下时清空，之后的点击不应重复派发。
    fireEvent.mouseDown(clear);
    fireEvent.click(clear, { detail: 1 });
  } else {
    // 键盘激活原生按钮只产生点击事件。
    fireEvent.click(clear, { detail: 0 });
  }
  expect(change).toHaveBeenCalledTimes(1);
  expect(change).toHaveBeenCalledWith(undefined, undefined);
  expect(screen.queryByRole('button', { name: '清空选择' })).toBeNull();
  expect(screen.getByRole('combobox', { name: '状态' })).toHaveFocus();
});

/**
 * 同一保存操作的通知更新时仍保留去重标识和可读的正文。
 */
function NoticeActions() {
  const { message, modal } = useAppFeedback();
  return (
    <>
      {/* 未显式指定样式的业务弹窗也应居中并保留操作带。 */}
      <button onClick={() => modal.confirm({ title: '核对修改', cancelText: '继续编辑' })}>
        核对修改
      </button>
      <button onClick={() => message.success('已保存')}>显示结果</button>
      <button onClick={() => message.error({ key: 'save-model', content: '请检查输入' })}>
        显示错误
      </button>
    </>
  );
}

/**
 * 提交完成或失败时，提示框不能把组件库的英文图标名插进正文。
 */
it('操作提示保留中文内容并合并同一次保存的错误', async () => {
  renderPage(<NoticeActions />, '/models', []);
  fireEvent.click(screen.getByText('显示结果'));
  expect(await screen.findByText('已保存')).toBeVisible();
  fireEvent.click(screen.getByText('显示错误'));
  fireEvent.click(screen.getByText('显示错误'));
  expect(await screen.findByText('请检查输入')).toBeVisible();
  expect(screen.queryAllByRole('img')).toHaveLength(0);
});

/**
 * 基础样式不能依赖每个页面单独记得指定确认类名。
 */
it('普通确认自动居中并使用共用内距', async () => {
  renderPage(<NoticeActions />, '/models', []);
  fireEvent.click(screen.getByText('核对修改'));
  const dialog = await screen.findByRole('dialog');
  expect(dialog.closest('.app-confirm-dialog')).not.toBeNull();
  expect(dialog.closest('.ant-modal-centered')).not.toBeNull();
  fireEvent.click(within(dialog).getByText('继续编辑'));
});

/**
 * 日期起止输入各自具名，分隔符只读可见的中文。
 */
it('日期范围保留中文端点和分隔符', () => {
  renderPage(<QueryDateRange label="统计日期" />, '/knowledge-dashboard', []);
  expect(screen.getByRole('textbox', { name: '统计日期（开始）' })).toBeVisible();
  expect(screen.getByRole('textbox', { name: '统计日期（结束）' })).toBeVisible();
  expect(screen.getByText('至')).toBeVisible();
  expect(screen.queryByLabelText('to')).toBeNull();
});

/**
 * 有业务含义的图标必须能区分完成与失败。
 */
it('步骤保留中文状态和后续序号', () => {
  renderPage(
    <Steps
      iconRender={renderStepIcon}
      current={1}
      status="error"
      items={[{ title: '范围核对' }, { title: '候选构建' }, { title: '相关验证' }]}
    />,
    '/releases',
    [],
  );
  expect(screen.getByRole('img', { name: '已完成' })).toBeVisible();
  expect(screen.getByRole('img', { name: '失败' })).toBeVisible();
  expect(screen.getByText('3')).toBeVisible();
});
