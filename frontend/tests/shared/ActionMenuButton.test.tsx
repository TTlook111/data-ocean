import { fireEvent, screen, waitFor } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { renderPage } from '../helpers/renderPage';
import { ActionMenuButton } from '../../src/shared/ActionMenuButton';

/** 按键确认应只办理一次。浏览器不应把同一次回车再次派给新弹窗的关闭按钮。 */
it('回车确认当前菜单项后消费默认动作，保留组件的单次选择', async () => {
  const choose = vi.fn();
  renderPage(
    <ActionMenuButton
      placement="bottomLeft"
      menu={{ items: [{ key: 'grant-limit', label: '调整授予上限' }], onClick: choose }}
    >
      更多
    </ActionMenuButton>,
    '/',
    [],
  );
  const trigger = screen.getByRole('button', { name: '更多' });
  expect(fireEvent.keyDown(trigger, { key: 'Enter', which: 13, keyCode: 13 })).toBe(true);
  fireEvent.click(trigger);
  const entry = await screen.findByRole('menuitem', { name: '调整授予上限' });
  entry.focus();
  const allowDefault = fireEvent.keyDown(entry, {
    key: 'Enter',
    which: 13,
    keyCode: 13,
    cancelable: true,
  });
  expect(choose).toHaveBeenCalledOnce();
  expect(choose.mock.calls[0][0].key).toBe('grant-limit');
  expect(allowDefault).toBe(false);
  await waitFor(() => expect(trigger).toHaveAttribute('aria-expanded', 'false'));
});
it('Esc 只关闭菜单，焦点回到原入口并且不办理', async () => {
  const choose = vi.fn();
  renderPage(
    <ActionMenuButton
      placement="bottomLeft"
      menu={{ items: [{ key: 'pause', label: '暂停定时' }], onClick: choose }}
    >
      更多
    </ActionMenuButton>,
    '/',
    [],
  );
  const trigger = screen.getByRole('button', { name: '更多' });
  fireEvent.click(trigger);
  const entry = await screen.findByRole('menuitem', { name: '暂停定时' });
  entry.focus();
  fireEvent.keyDown(entry, { key: 'Escape', which: 27, keyCode: 27 });
  await waitFor(() => expect(trigger).toHaveFocus());
  expect(choose).not.toHaveBeenCalled();
});
