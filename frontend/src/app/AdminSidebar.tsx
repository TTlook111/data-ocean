import { useEffect, useLayoutEffect, useRef, type CSSProperties } from 'react';
import { ConfigProvider, Layout, Menu, type MenuProps, type ThemeConfig } from 'antd';
import { RightOutlined } from '@ant-design/icons';

/**
 * 后台外壳提供菜单权限、分组状态与已经生效的路由。
 */
interface AdminSidebarProps {
  /** 按当前账号权限筛选后的菜单结构。 */
  items: NonNullable<MenuProps['items']>;
  /** 当前路由条目的标识，详情与列表共用菜单项时仍可检查滚动位置。 */
  routeKey: string;
  /** 当前页面所属菜单项的键。 */
  selectedKey?: string;
  /** 当前展开的分组，可同时保留多个。 */
  openKeys: string[];
  /** 保存鼠标或键盘改变后的分组状态。 */
  onOpenChange: NonNullable<MenuProps['onOpenChange']>;
  /** 通过后台的统一入口切换页面。 */
  onNavigate: (key: string) => void;
}

/**
 * 组件库管理收起后的隐藏，分组尺寸由侧栏的网格过渡管理。
 */
const groupMotion: MenuProps['motion'] = {
  /** 用独立名称标记分组生命周期，沿用菜单原有的显隐管理。 */
  motionName: 'admin-sidebar-group',
  /** 初次渲染的分组直接取得可见状态。 */
  motionAppear: false,
  /** 展开由 CSS 立即接管，无需等待组件库的进入步骤。 */
  motionEnter: false,
  /** 可见性过渡结束事件未产生时，仍可完成隐藏。 */
  motionDeadline: 380,
};

/** 侧栏各交互态使用透明菜单行，其他菜单继续读取原主题。 */
const sidebarTheme: ThemeConfig = {
  components: {
    Menu: {
      itemHoverBg: 'transparent',
      itemActiveBg: 'transparent',
      itemSelectedBg: 'transparent',
    },
  },
};

/**
 * 目标行完成布局后按最近边缘定位，已可见时保留侧栏位置。
 */
function revealSelected(row: HTMLElement, submenu: HTMLElement | null) {
  if (!row.getClientRects().length || (submenu && submenu.clientHeight < submenu.scrollHeight)) {
    // 分组尚未完全展开，先等待它具备完整的布局尺寸。
    return false;
  }

  row.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  return true;
}

/**
 * 复用 Ant Design 的菜单、键盘导航和展开状态，附加分组与选中项动效。
 */
export function AdminSidebar({
  items,
  routeKey,
  selectedKey,
  openKeys,
  onOpenChange,
  onNavigate,
}: AdminSidebarProps) {
  const sidebar = useRef<HTMLDivElement>(null);
  const previousMarker = useRef<HTMLElement | null>(null);
  const markerAnimations = useRef<Animation[]>([]);
  const pendingReveal = useRef<ResizeObserver | null>(null);

  useLayoutEffect(() => {
    // 在绘制前读取上一个定位点的实时位置，连续切换时接续当前画面。
    const next = sidebar.current?.querySelector<HTMLElement>(
      '[aria-current="page"] .admin-sidebar-marker',
    );
    const previous = previousMarker.current;
    previousMarker.current = next ?? null;
    if (previous === next) return;

    const sameGroup = Boolean(previous && next && previous.closest('ul') === next.closest('ul'));
    const previousTop = previous?.getBoundingClientRect().top ?? 0;
    markerAnimations.current.forEach((animation) => animation.cancel());
    markerAnimations.current = [];

    if (
      !previous?.isConnected ||
      !next?.animate ||
      window.matchMedia('(prefers-reduced-motion: reduce)').matches
    ) {
      // 首次抵达、会话变更与减少动态效果时直接显示最终状态。
      return;
    }

    if (sameGroup) {
      // 同组定位点沿右侧对齐线移动，菜单文字与实际路由先更新。
      const distance = previousTop - next.getBoundingClientRect().top;
      markerAnimations.current = [
        next.animate([{ transform: `translateY(${distance}px)` }, { transform: 'translateY(0)' }], {
          duration: 230,
          easing: 'cubic-bezier(.22, .72, .32, 1)',
          fill: 'backwards',
        }),
      ];
      return;
    }

    // 跨组时交替淡出和淡入，定位点不会经过无关页面。
    markerAnimations.current = [
      previous.animate([{ opacity: 1 }, { opacity: 0 }], { duration: 120, fill: 'backwards' }),
      next.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 160, fill: 'backwards' }),
    ];
  }, [selectedKey]);

  useEffect(() => {
    // 仅由路由触发定位，已展开的目标可以立即定位。
    const row = sidebar.current?.querySelector<HTMLElement>('[aria-current="page"]');
    if (!row) return;

    const submenu = row.closest<HTMLElement>('.ant-menu-sub');
    if (revealSelected(row, submenu) || !submenu) return;

    // 等待目标分组长到完整高度，同一路由只自动定位一次。
    const observer = new ResizeObserver(() => {
      if (pendingReveal.current === observer && revealSelected(row, submenu)) {
        // 完成后释放观察，之后的手动展开不受这次路由影响。
        observer.disconnect();
        pendingReveal.current = null;
      }
    });
    pendingReveal.current = observer;
    observer.observe(submenu);

    return () => {
      // 后续路由替换或侧栏卸载时停止等待。
      observer.disconnect();
      pendingReveal.current = null;
    };
  }, [routeKey, selectedKey]);

  useEffect(() => {
    // 离开后台时取消未完成的动画，避免保留已经卸载的菜单节点。
    return () => {
      markerAnimations.current.forEach((animation) => animation.cancel());
    };
  }, []);

  /**
   * 为页面入口标注当前状态，并保留独立的定位点与文字运动层。
   */
  function renderItem(item: AdminSidebarProps['items'][number], index: number) {
    if (!item || !('label' in item) || 'children' in item) return item;

    return {
      ...item,
      'aria-current': item.key === selectedKey ? ('page' as const) : undefined,
      label: (
        <>
          {/* 右侧定位点只表达当前页，点击区域仍由 Ant Design 管理。 */}
          <span className="admin-sidebar-marker" aria-hidden="true" />
          <span
            className="admin-sidebar-label"
            style={{ '--sidebar-item-delay': `${Math.min(index, 4) * 36}ms` } as CSSProperties}
          >
            {item.label}
          </span>
        </>
      ),
    };
  }

  // 业务和管理功能以间距分隔，分组顺序与权限过滤结果保持一致。
  const menuItems = items.map((item, index) =>
    item && 'children' in item && item.children
      ? {
          ...item,
          className:
            item.key === 'people-group'
              ? [item.className, 'admin-sidebar-operations-start'].filter(Boolean).join(' ')
              : item.className,
          children: item.children.map(renderItem),
        }
      : renderItem(item, index),
  );

  return (
    <Layout.Sider
      ref={sidebar}
      width="var(--admin-sidebar-width, 216px)"
      theme="light"
      className="admin-sidebar"
    >
      {/* 分组与菜单项继续使用组件库的键盘处理和可访问名称。 */}
      <ConfigProvider theme={sidebarTheme}>
        <Menu
          mode="inline"
          inlineIndent={12}
          aria-label="后台管理菜单"
          expandIcon={
            <span aria-hidden="true">
              <RightOutlined />
            </span>
          }
          forceSubMenuRender
          motion={groupMotion}
          openKeys={openKeys}
          onOpenChange={(keys) => {
            // 手动操作分组时以用户所处的位置为准，取消尚未生效的自动定位。
            pendingReveal.current?.disconnect();
            pendingReveal.current = null;
            onOpenChange(keys);
          }}
          selectedKeys={selectedKey ? [selectedKey] : []}
          onClick={({ key }) => onNavigate(key)}
          items={menuItems}
        />
      </ConfigProvider>
    </Layout.Sider>
  );
}
