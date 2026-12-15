import { Modal } from 'antd';
import { useEffect, useState } from 'react';
import { useBlocker } from 'react-router';
import { discardChangesOptions } from '../../shared/discardChangesDialog';

/**
 * 正文仅在工作台挂载期间有效。编辑后解除与原回执的关联。
 */
type QueryDraft = {
  /** 原样保留输入框中的换行和空格。 */
  text: string;
  /** 此版本已发送但受理情况未知时对应的命令。 */
  command?: string;
};

/**
 * 同一账号的不同来源和轮次各自保留草稿，离开工作台才会丢失全部输入。
 */
export function useQueryDrafts(context: string) {
  // 弹窗跟随工作台卸载，登录失效或更换账号后不能继续操作旧草稿。
  const [modal, dialogs] = Modal.useModal();
  const [drafts, setDrafts] = useState<Map<string, QueryDraft>>(() => new Map());
  const current = drafts.get(context);
  const dirty = Array.from(drafts.values()).some((item) => item.text.trim());
  const blocker = useBlocker(({ currentLocation, nextLocation }) => {
    // 切换问数上下文不会卸载工作台，登录失效和强制改密也不能被草稿阻止。
    return (
      dirty &&
      nextLocation.pathname !== currentLocation.pathname &&
      !['/login', '/password/initial'].includes(nextLocation.pathname)
    );
  });

  useEffect(() => {
    // 仅有未发送正文时注册浏览器刷新和关闭提醒。
    if (!dirty) return;
    /**
     * 由浏览器展示原生离开确认，不把问题内容传给外部存储。
     */
    function warnBeforeUnload(event: BeforeUnloadEvent) {
      event.preventDefault();
    }
    window.addEventListener('beforeunload', warnBeforeUnload);
    return () => window.removeEventListener('beforeunload', warnBeforeUnload);
  }, [dirty]);

  useEffect(() => {
    // 后台菜单、权限入口和浏览器后退共用路由拦截。
    if (blocker.state !== 'blocked') return;
    const dialog = modal.confirm({
      ...discardChangesOptions,
      title: '放弃未发送的问题？',
      content: '离开工作台后，所有问数草稿都会丢失。',
      okText: '放弃并离开',
      onOk: () => blocker.proceed(),
      onCancel: () => blocker.reset(),
    });
    return () => dialog.destroy();
  }, [blocker, modal]);

  /**
   * 发送回包沿用发起时的上下文，切换后不会清除其他位置的输入。
   */
  function changeDraft(text: string, command?: string) {
    setDrafts((previous) => {
      // 空输入直接移除，避免在内存中积累已经发送的历史位置。
      const next = new Map(previous);
      if (text) next.set(context, { text, command });
      else next.delete(context);
      return next;
    });
  }

  /**
   * 新建只影响当前新问，主动注销则要在调用接口前确认所有草稿。注销失败保留原文。
   */
  function confirmDiscard(action: 'new' | 'logout', proceed: () => void) {
    const logout = action === 'logout';
    if (!(logout ? dirty : current?.text.trim())) return proceed();
    modal.confirm({
      ...discardChangesOptions,
      title: logout ? '放弃未发送的问题？' : '放弃当前草稿？',
      content: logout ? '退出登录后，所有问数草稿都会丢失。' : '新建问数会清空当前输入。',
      okText: logout ? '放弃并退出' : '放弃草稿',
      onOk: proceed,
    });
  }

  return {
    draft: current?.text ?? '',
    draftCommand: current?.command,
    changeDraft,
    confirmDiscard,
    dialogs,
  };
}
