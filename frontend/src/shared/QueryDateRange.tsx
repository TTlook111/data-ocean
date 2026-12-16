import { CalendarOutlined } from '@ant-design/icons';
import { DatePicker } from 'antd';
import { useId } from 'react';
import type { ComponentProps } from 'react';

/**
 * 组件库在分隔符外层写死了英文名称，移除后读屏可直接读取中文“至”。
 */
function clearEnglishSeparatorLabel(separator: HTMLSpanElement | null) {
  const wrapper = separator?.parentElement;
  if (wrapper?.getAttribute('aria-label') === 'to') {
    // 后续组件库若支持本地化，保留其新名称。
    wrapper.removeAttribute('aria-label');
  }
}

/**
 * 后台查询统一使用可清除的中文双月日期范围，并标注起止两个输入。
 */
export function QueryDateRange({
  label,
  ...props
}: ComponentProps<typeof DatePicker.RangePicker> & {
  /** 当前业务日期范围的名称。 */
  label: string;
}) {
  const start = useId();
  const end = useId();
  return (
    <>
      {/* 占位说明当前端点，读屏同时获得业务日期名称。 */}
      <label className="sr-only" htmlFor={start}>
        {label}（开始）
      </label>
      <label className="sr-only" htmlFor={end}>
        {label}（结束）
      </label>
      <DatePicker.RangePicker
        // 双月面板无法向任一侧完整展开时，横向移回可见窗口。
        popupAlign={{ overflow: { adjustX: true, adjustY: true, shiftX: true } }}
        {...props}
        id={{ start, end }}
        className="query-range-picker"
        prefix={<CalendarOutlined aria-hidden />}
        suffixIcon={null}
        separator={<span ref={clearEnglishSeparatorLabel}>至</span>}
        placement="bottomRight"
        placeholder={['开始日期', '结束日期']}
        format="YYYY-MM-DD"
      />
    </>
  );
}
