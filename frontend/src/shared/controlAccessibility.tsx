import {
  CalendarOutlined,
  CheckCircleFilled,
  CheckOutlined,
  CloseCircleFilled,
  CloseOutlined,
  DownOutlined,
  EllipsisOutlined,
  ExclamationCircleFilled,
  EyeInvisibleOutlined,
  EyeOutlined,
  InfoCircleFilled,
  LeftOutlined,
  RightOutlined,
  SearchOutlined,
  UpOutlined,
} from '@ant-design/icons';
import {
  App,
  type ConfigProviderProps,
  type MessageArgsProps,
  type PaginationProps,
  type StepsProps,
} from 'antd';
import { cloneElement, isValidElement, useMemo, type AriaAttributes } from 'react';

// 提示内容由正文表达，图标保留原有的视觉区分。
const statusIcons = {
  // 一般提示。
  infoIcon: <InfoCircleFilled aria-hidden />,
  // 办理成功。
  successIcon: <CheckCircleFilled aria-hidden />,
  // 操作警告。
  warningIcon: <ExclamationCircleFilled aria-hidden />,
  // 操作失败。
  errorIcon: <CloseCircleFilled aria-hidden />,
};

/**
 * 操作提示的图标只支持逐条配置。复用应用实例，保留弹窗上下文和同一操作的消息更新。
 */
export function useAppFeedback() {
  const { message, modal } = App.useApp();
  // 离开表单的确认逻辑依赖稳定的消息实例，普通重渲染不应重复触发。
  const notices = useMemo(() => {
    /**
     * 简单提示只需正文，带标识的提示沿用原有配置。
     */
    function notice(type: 'info' | 'success' | 'warning' | 'error') {
      // 保留消息标识、持续时间和关闭回调，业务自定义图标仍优先。
      return (value: string | MessageArgsProps) =>
        message[type]({
          icon: statusIcons[`${type}Icon`],
          ...(typeof value === 'string' ? { content: value } : value),
        });
    }
    return {
      info: notice('info'),
      success: notice('success'),
      warning: notice('warning'),
      error: notice('error'),
    };
  }, [message]);
  // 命令式确认也必须有独立的内容边距和操作区。保持实例稳定，避免输入时重复弹出。
  const dialogs = useMemo(
    () => ({
      ...modal,
      /** 复用统一确认样式，同时保留具体业务指定的焦点、宽度和自定义类。 */
      confirm: (options: Parameters<typeof modal.confirm>[0]) =>
        modal.confirm({
          centered: true,
          ...options,
          className: options.className?.split(/\s+/).includes('app-confirm-dialog')
            ? options.className
            : ['app-confirm-dialog', options.className].filter(Boolean).join(' '),
        }),
    }),
    [modal],
  );
  return { message: notices, modal: dialogs };
}

/**
 * 下拉框用鼠标按下事件清空。键盘与辅助技术只触发点击，转交原组件清空并恢复焦点。
 */
function ClearSelection() {
  return (
    <button
      className="select-clear-button"
      type="button"
      aria-label="清空选择"
      onKeyDown={(event) => {
        // 激活清空按钮时不让选择器同时打开候选项。
        if (event.key === 'Enter' || event.key === ' ') event.stopPropagation();
      }}
      onClick={(event) => {
        // 鼠标已由组件处理，避免重复触发业务变更。
        if (event.detail !== 0) return;
        event.currentTarget.dispatchEvent(
          new MouseEvent('mousedown', { bubbles: true, cancelable: true }),
        );
      }}
    >
      <CloseCircleFilled aria-hidden />
    </button>
  );
}

// 弹窗和抽屉共用关闭动作，业务仍可控制关闭入口的显隐和位置。
const closeButton = {
  // 名称属于外层按钮。
  closable: { 'aria-label': '关闭' },
  // 叉号仅作提示，避免重复朗读。
  closeIcon: <CloseOutlined aria-hidden />,
};

/**
 * 通过组件库的公共配置统一弹层和表单控件名称，装饰图标不参与命名。
 */
export const controlAccessibility = {
  // 保留弹窗样式与确认提示的状态区分。
  modal: { className: 'app-dialog', ...closeButton, ...statusIcons },
  // 抽屉无需额外状态图标。
  drawer: closeButton,
  // 提示条正文提供完整信息。
  alert: statusIcons,
  collapse: {
    // 折叠标题已有展开状态，箭头只负责指示方向。
    expandIcon: ({ isActive }) => <RightOutlined aria-hidden rotate={isActive ? 90 : undefined} />,
  },
  tabs: {
    more: {
      // 页签溢出时显示的省略号是菜单按钮的唯一内容。
      icon: (
        <>
          <EllipsisOutlined aria-hidden />
          <span className="sr-only">更多页签</span>
        </>
      ),
    },
  },
  inputSearch: {
    // 搜索按钮只有图标，需要保留独立的操作名称。
    searchIcon: (
      <>
        <SearchOutlined aria-hidden />
        <span className="sr-only">搜索</span>
      </>
    ),
  },
  select: {
    // 展开状态由组合框自身提供。
    suffixIcon: <DownOutlined aria-hidden />,
    // 仅在允许清空且有值时由选择器显示。
    clearIcon: <ClearSelection />,
  },
  datePicker: {
    // 日期输入由表单或日期范围组件提供名称。
    suffixIcon: <CalendarOutlined aria-hidden />,
    // 日期清空按钮使用语言包提供的名称。
    clearIcon: <CloseCircleFilled aria-hidden />,
  },
  inputPassword: {
    // 显隐按钮自身已按中文语言包提供操作名称。
    iconRender: (visible) =>
      visible ? <EyeOutlined aria-hidden /> : <EyeInvisibleOutlined aria-hidden />,
  },
} satisfies ConfigProviderProps;

// 只在原有搜索下拉框展开时替换图标，不改变其他下拉框的搜索能力。
export const selectSearchIcon = <SearchOutlined aria-hidden />;

// 清空按钮从内容获得名称，仍由输入组件负责点击、聚焦和清空。
export const inputClear = {
  clearIcon: (
    <>
      <CloseCircleFilled aria-hidden />
      <span className="sr-only">清空输入</span>
    </>
  ),
};

/**
 * 数字框只开放图标配置，内置增减按钮的英文名称固定在图标外层。
 * 挂载时只为该图标所属的按钮命名，保留组件原生步进、长按和禁用状态。
 */
function stepLabel(label: string) {
  return (icon: HTMLSpanElement | null) => {
    // 只定位当前步进按钮，不扫描页面中的其他数字框。
    icon?.closest('[role="button"]')?.setAttribute('aria-label', label);
  };
}

// 通过图标的挂载回调覆盖数值控件首次出现和重新启用两种情况。
export const numberControls = {
  upIcon: <UpOutlined aria-hidden ref={stepLabel('增加数值')} />,
  downIcon: <DownOutlined aria-hidden ref={stepLabel('减少数值')} />,
};

/**
 * 步骤的对勾和叉号独立表达状态，给读屏保留含义，其余步骤仍使用原序号。
 */
export const renderStepIcon: NonNullable<StepsProps['iconRender']> = (
  original,
  { item, components: { Icon } },
) => {
  if (item.status === 'finish') {
    // 完成步骤不再显示序号。
    return (
      <Icon>
        <CheckOutlined aria-label="已完成" />
      </Icon>
    );
  }
  if (item.status === 'error') {
    // 错误状态区别于可操作的关闭按钮。
    return (
      <Icon>
        <CloseOutlined aria-label="失败" />
      </Icon>
    );
  }
  return original;
};

/**
 * 翻页按钮保留组件的事件和禁用状态。跨页跳转由外层可聚焦的列表项提供中文名称。
 */
export const renderPageItem: NonNullable<PaginationProps['itemRender']> = (_, type, element) => {
  if (type === 'page' || !isValidElement<AriaAttributes>(element)) return element;
  if (type === 'prev' || type === 'next') {
    // 上下页的名称属于按钮，方向图标不单独朗读。
    const previous = type === 'prev';
    return cloneElement(
      element,
      { 'aria-label': previous ? '上一页' : '下一页' },
      previous ? <LeftOutlined aria-hidden /> : <RightOutlined aria-hidden />,
    );
  }
  // 省略号和双箭头只作视觉提示。
  return cloneElement(element, { 'aria-hidden': true });
};
