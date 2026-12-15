import { ReloadOutlined } from '@ant-design/icons';
import { Button, ConfigProvider, Segmented, Select, Typography } from 'antd';
import type { ThemeConfig } from 'antd';
import dayjs from 'dayjs';
import { useMemo, useState } from 'react';
import { QueryDateRange } from '../../shared/QueryDateRange';
import { displayTime } from '../../shared/Records';
import type { DashboardRange, DashboardReport, OverviewReport } from './types';
import type { useOverview } from './useOverview';

/**
 * 看板分段控件使用原型的中性轨道和白色选中项。
 */
const periodTheme: ThemeConfig = {
  components: {
    Segmented: {
      /** 日期组轨道。 */
      trackBg: '#f3f5f8',
      /** 当前统计期间。 */
      itemSelectedBg: '#ffffff',
      /** 当前分段文字。 */
      itemSelectedColor: '#1f2937',
    },
  },
};

const grainLabels = { DAY: '按天', WEEK: '按周', MONTH: '按月' };

/**
 * 来源和期间工具栏对两类看板保持统一尺度。
 */
export function OverviewToolbar<
  R extends OverviewReport<DashboardRange> &
    Partial<Pick<DashboardReport<DashboardRange>, 'sources'>>,
>({
  view,
  refreshLabel,
  showContext = true,
  datePicker,
}: {
  /** 已应用的来源、期间和读取结果。 */
  view: ReturnType<typeof useOverview<DashboardRange, R>>;
  /** 按模块区分手动刷新动作。 */
  refreshLabel: string;
  /** 按来源统计的看板展示来源和统计时效。 */
  showContext?: boolean;
  /** 在报表重新读取时由页面保持日历是否打开。 */
  datePicker?: {
    /** 日期范围面板是否展开。 */
    open: boolean;
    /** 同步日期选择器与外层面板的开关。 */
    onOpenChange: (open: boolean) => void;
  };
}) {
  const { data, report, refresh, range, period, today, apply, chooseSource } = view;
  const [refreshing, setRefreshing] = useState(false);
  const [invalidRange, setInvalidRange] = useState(false);
  // 拒绝倒置输入时整组丢弃控件暂存的两个端点，避免收起时二次提交。
  const [pickerVersion, setPickerVersion] = useState(0);
  const [calendarOpen, setCalendarOpen] = useState(false);
  const setOpen = datePicker?.onOpenChange ?? setCalendarOpen;
  // 保持已应用区间的引用稳定，后台定时核权不能把正在编辑的日期重置。
  const appliedDates = useMemo<[dayjs.Dayjs, dayjs.Dayjs]>(
    () => [dayjs(range.fromDate), dayjs(range.toDate)],
    [range.fromDate, range.toDate],
  );

  /**
   * 手动刷新给出局部等待反馈；后台核权过程保持安静。
   */
  async function refreshReport() {
    setRefreshing(true);
    try {
      // 已有读请求时沿用该请求，避免重复打断。
      await refresh();
    } finally {
      // 读完后恢复刷新入口。
      setRefreshing(false);
    }
  }

  return (
    <section className="overview-toolbar" aria-label="统计范围">
      {/* 来源和统计时效保持在同一组。 */}
      {showContext && (
        <div className="overview-filter">
          <Select
            aria-label="统计数据源"
            value={range.sourceId}
            disabled={!data?.sources?.length}
            options={[
              { value: '', label: '全部数据源' },
              ...(data?.sources ?? []).map((source) => ({ value: source.id, label: source.name })),
            ]}
            onChange={chooseSource}
          />
          {data?.total && (
            <span className="overview-as-of">
              {grainLabels[data.grain]} · 截至 {displayTime(data.asOf)}
            </span>
          )}
        </div>
      )}
      {/* 快捷范围和自定义日期共享实际应用条件。 */}
      <div className="overview-filter">
        <ConfigProvider theme={periodTheme}>
          <Segmented
            aria-label="统计时间范围"
            value={period}
            options={[
              { label: '近7天', value: '7' },
              { label: '近30天', value: '30' },
              { label: '自定义', value: 'custom' },
            ]}
            onChange={(value) => {
              // 切换期间时清除上一轮错误，打开自定义时保留当前区间供编辑。
              setInvalidRange(false);
              if (value === 'custom') {
                // 调用看板在选择自定义时直接打开起止日期。
                if (datePicker) datePicker.onOpenChange(true);
                else apply(range.sourceId, value, range.fromDate, range.toDate);
              } else {
                setOpen(false);
                apply(range.sourceId, value);
              }
            }}
          />
        </ConfigProvider>
        {/* 日期按原顺序校验，错误区间不能改变地址、下钻或当前报表。 */}
        <div className="overview-dates">
          <QueryDateRange
            label="统计日期"
            key={pickerVersion}
            value={appliedDates}
            allowClear={false}
            order={false}
            maxDate={today}
            status={invalidRange ? 'error' : undefined}
            open={datePicker?.open ?? calendarOpen}
            onOpenChange={(open) => {
              // 重新编辑时移除上一轮提示。
              if (open) setInvalidRange(false);
              setOpen(open);
            }}
            onChange={(dates) => {
              // 只应用完整的有序区间，允许用户明确选择同一天。
              if (!dates?.[0] || !dates[1]) return;
              setOpen(false);
              if (dates[0].isAfter(dates[1], 'day')) {
                // 保留已生效值，让关闭后的输入框和日历回到同一区间。
                setPickerVersion((version) => version + 1);
                setInvalidRange(true);
                return;
              }
              setInvalidRange(false);
              apply(
                range.sourceId,
                'custom',
                dates[0].format('YYYY-MM-DD'),
                dates[1].format('YYYY-MM-DD'),
              );
            }}
          />
          {/* 错误紧邻日期，并由读屏主动播报恢复结果。 */}
          {invalidRange && (
            <Typography.Text type="danger" role="alert">
              开始日期不能晚于结束日期，已恢复原范围
            </Typography.Text>
          )}
        </div>
        <Button
          type="text"
          aria-label={refreshing ? '正在刷新统计' : refreshLabel}
          aria-busy={refreshing}
          title={refreshLabel}
          icon={<ReloadOutlined aria-hidden />}
          loading={refreshing}
          disabled={report.isPending}
          onClick={() => void refreshReport()}
        />
      </div>
    </section>
  );
}
