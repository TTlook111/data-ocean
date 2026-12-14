import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import type { ReactNode } from 'react';
import { MemoryRouter } from 'react-router';
import { controlAccessibility } from '../controlAccessibility';
import { SessionContext } from '../session';

/**
 * 为页面交互测试隔离路由、登录权限和查询缓存，避免自动重试掩盖首次错误。
 */
export function renderPage(page: ReactNode, path: string, permissionCodes: string[]) {
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <ConfigProvider
      {...controlAccessibility}
      locale={zhCN}
      button={{ autoInsertSpace: false }}
      theme={{ token: { motion: false } }}
    >
      <App>
        <QueryClientProvider client={cache}>
          <MemoryRouter initialEntries={[path]}>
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
          </MemoryRouter>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
}
