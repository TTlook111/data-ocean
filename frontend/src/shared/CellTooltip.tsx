import { Tooltip } from 'antd';
import { useLayoutEffect, useRef, useState, type ComponentRef, type ReactElement } from 'react';

/**
 * 按单行单元格的实际溢出决定是否提示全文。已有按钮直接作为触发器，避免嵌套焦点。
 */
export function CellTooltip({
  text,
  children,
}: {
  /** 当前列表记录允许展示的完整文本。 */
  text: string;
  /** 已有的单行记录入口，省略时渲染普通文本。 */
  children?: ReactElement;
}) {
  const tooltip = useRef<ComponentRef<typeof Tooltip>>(null);
  const [clipped, setClipped] = useState(false);
  const [open, setOpen] = useState(false);

  useLayoutEffect(() => {
    // 文本变化、列宽重分配和浏览器缩放都可能改变省略状态。
    const element = tooltip.current?.nativeElement;
    if (!element) return;
    /**
     * 测量实际承载省略号的元素，短文本不占用额外的键盘停靠点。
     */
    const measure = () => {
      const overflow = element.scrollWidth > element.clientWidth;
      setClipped(overflow);
      // 文字已完整显示时清除上次悬停状态，防止再次缩窄时浮层自行出现。
      if (!overflow) setOpen(false);
    };
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    return () => observer.disconnect();
  }, [text]);

  return (
    <Tooltip
      ref={tooltip}
      title={<span className="cell-tooltip-text">{text}</span>}
      open={clipped && open}
      onOpenChange={(visible) => setOpen(clipped && visible)}
      trigger={['hover', 'focus']}
      mouseEnterDelay={0.25}
      destroyOnHidden
    >
      {/* 原文始终作为文本节点保留，只有显示区域受列宽限制。 */}
      {children ?? (
        <span className="cell-text" tabIndex={clipped ? 0 : undefined}>
          {text}
        </span>
      )}
    </Tooltip>
  );
}
