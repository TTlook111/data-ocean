import { Tooltip } from 'antd';
import type { Conversation } from './types';
import styles from './query.module.css';

// 与工作台其他时间统一采用上海时区，整列共用一个格式器，完整时间保留到秒。
const historyClock = new Intl.DateTimeFormat('sv-SE', {
  // 分组和显示使用同一个业务日期。
  timeZone: 'Asia/Shanghai',
  // 日期按年、月、日排列。
  dateStyle: 'short',
  // 用 24 小时制显示时、分、秒。
  timeStyle: 'medium',
});

/**
 * 最近对话与搜索结果共用时间和定位规则，标题相同的会话仍各自独立。
 */
export function ConversationHistory({
  items,
  selectedId,
  onSelect,
}: {
  /** 当前来源下按服务端顺序返回的可见会话。 */
  items: Conversation[];
  /** 工作台已核实的当前会话。 */
  selectedId?: string;
  /** 选中后由工作台打开该会话的最新轮次。 */
  onSelect: (conversation: Conversation) => void;
}) {
  const today = historyClock.format(new Date()).slice(0, 10);
  const minuteCounts = new Map<string, number>();
  const secondCounts = new Map<string, number>();
  const rows = items.map((conversation) => {
    // 同名且更新时间落在同一分钟的记录需要显示秒，翻页追加后一起重新核对。
    const instant = Date.parse(conversation.updatedAt);
    const full = Number.isFinite(instant) ? historyClock.format(instant) : '';
    const minute = full.slice(0, 16) + conversation.title;
    const second = full + conversation.title;
    // 显示到秒仍相同时沿用服务端顺序，不用标题或时间替代会话编号。
    const order = (secondCounts.get(second) ?? 0) + 1;
    minuteCounts.set(minute, (minuteCounts.get(minute) ?? 0) + 1);
    secondCounts.set(second, order);
    return { conversation, full, minute, second, order, isToday: full.startsWith(today) };
  });

  return [true, false].map((isToday) => {
    // 今天和最近保留各自的原始顺序，空组不显示标题。
    const group = rows.filter((row) => row.isToday === isToday);
    if (!group.length) return null;
    const label = isToday ? '今天' : '最近';
    return (
      <div key={label} className={styles.historyGroup}>
        <span className={styles.historyHeading}>{label}</span>
        {group.map(({ conversation, full, minute, second, order }) => {
          // 今天省略日期，同年省略年份，跨年保留完整日期。
          const start = isToday ? 11 : full.slice(0, 4) === today.slice(0, 4) ? 5 : 0;
          const time = full.slice(start, minuteCounts.get(minute) === 1 ? 16 : 19);
          const total = secondCounts.get(second) ?? 1;
          const position = total > 1 ? ` · ${order}/${total}` : '';
          const description = full ? '更新于 ' + full + position : undefined;
          return (
            <Tooltip
              key={conversation.id}
              placement="right"
              trigger={['hover', 'focus']}
              mouseEnterDelay={0.25}
              destroyOnHidden
              title={
                <>
                  {/* 侧栏只截断可见标题，悬停和键盘聚焦均能查看全文。 */}
                  <div className={styles.historyFullTitle}>{conversation.title}</div>
                  {description && <div>{description}</div>}
                </>
              }
            >
              <button
                className={styles.historyItem}
                type="button"
                aria-label={conversation.title}
                aria-description={description}
                aria-current={selectedId === conversation.id ? 'page' : undefined}
                onClick={() => onSelect(conversation)}
              >
                {/* 整行仅一个键盘停靠点，缺失时间时保留可用的会话入口。 */}
                <span className={styles.historyTitle}>{conversation.title}</span>
                {time && (
                  <span className={styles.historyTime}>
                    <time dateTime={conversation.updatedAt}>{time}</time>
                    {position}
                  </span>
                )}
              </button>
            </Tooltip>
          );
        })}
      </div>
    );
  });
}
