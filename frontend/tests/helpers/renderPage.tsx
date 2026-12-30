import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import type { ReactNode } from 'react';
import { createMemoryRouter, MemoryRouter, RouterProvider } from 'react-router';
import { controlAccessibility } from '../../src/shared/controlAccessibility';
import { SessionContext } from '../../src/shared/session';

/**
 * 为页面交互测试隔离路由、登录权限和查询缓存，避免自动重试掩盖首次错误。
 */
export function renderPage(page: ReactNode, path: string, permissionCodes: string[]) {
  return mountPage(<MemoryRouter initialEntries={[path]}>{page}</MemoryRouter>, permissionCodes);
}

/** 使用真实导航和离开拦截，允许用例触发后台刷新并核对返回位置。 */
export function renderRoutedPage(page: ReactNode, path: string, permissionCodes: string[]) {
  const router = createMemoryRouter([{ path: '*', element: page }], { initialEntries: [path] });
  return { ...mountPage(<RouterProvider router={router} />, permissionCodes), router };
}

/** 不同路由模式复用相同权限、语言、缓存和控件设置。 */
function mountPage(page: ReactNode, permissionCodes: string[]) {
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const view = render(
    <ConfigProvider
      {...controlAccessibility}
      locale={zhCN}
      button={{ autoInsertSpace: false }}
      theme={{ token: { motion: false } }}
    >
      <App>
        <QueryClientProvider client={cache}>
          {/* 在同一测试主体下只开放用例指定的功能。 */}
          <SessionContext.Provider
            value={{
              userId: '1',
              username: 'fixture',
              displayName: '测试用户',
              version: 1,
              mustChangePassword: false,
              securityVersion: '1',
              permissionCodes,
            }}
          >
            {page}
          </SessionContext.Provider>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
  return { ...view, cache };
}
