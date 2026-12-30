import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import { MemoryRouter } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { SessionContext } from '../../../src/shared/session';
import { OutputRulesPage } from '../../../src/modules/access/ConfigurationPages';
import type { OutputRulePreview } from '../../../src/modules/access/types';

vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

/**
 * 从正式规则列表进入新增或编辑弹窗，保留路由、表单和查询缓存。
 */
function mount() {
  const cache = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <ConfigProvider button={{ autoInsertSpace: false }} theme={{ token: { motion: false } }}>
      <App>
        <QueryClientProvider client={cache}>
          <MemoryRouter>
            <SessionContext.Provider
              value={{
                userId: '1',
                username: 'fixture',
                displayName: '规则管理员',
                version: 1,
                mustChangePassword: false,
                securityVersion: '1',
                permissionCodes: ['output-rules.view', 'output-rules.create', 'output-rules.edit'],
              }}
            >
              <OutputRulesPage />
            </SessionContext.Provider>
          </MemoryRouter>
        </QueryClientProvider>
      </App>
    </ConfigProvider>,
  );
}

/**
 * 新增使用服务端判定，返回修改后只能提交最后一次核对的正文和凭据。
 */
it('新增规则在保存前告知阻断后果，修改后重新核对', async () => {
  const unknown = '不得返回客户联系电话';
  const supported = '不得返回商品采购成本或采购单价';
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.startsWith('/access/rules?')) return { items: [], total: 0, pageNum: 1, pageSize: 10 };
    // 模拟服务端保存前去掉首尾空白，核对页应展示返回的正文。
    const content = (
      options?.body as {
        /** 提交到核对接口的规则正文。 */
        content: string;
      }
    ).content.trim();
    expect(path).toBe('/access/rules/impact-preview');
    return {
      action: 'OUTPUT_RULE_CREATE',
      affected: [],
      changes: [{ field: 'content', label: '输出限制', before: null, after: content }],
      sources: [],
      queryExecutable: content === supported,
      warnings: content === supported ? [] : ['引用后将阻断适用用户的问数'],
      reviewToken: content === supported ? 'second' : 'first',
    } satisfies OutputRulePreview;
  });
  vi.mocked(mutation).mockResolvedValue({});
  mount();
  fireEvent.click(await screen.findByRole('button', { name: '新增规则' }));
  const modal = within(screen.getByRole('dialog'));
  fireEvent.change(modal.getByLabelText('规则名称'), { target: { value: '业务限制' } });
  fireEvent.change(modal.getByLabelText('限制内容'), { target: { value: unknown } });
  fireEvent.click(modal.getByRole('button', { name: '核对' }));
  await waitFor(() => expect(modal.getByText('问数暂不支持此规则')).toBeVisible());
  expect(modal.getByText('引用后将阻断适用用户的问数')).toBeVisible();
  expect(modal.getByText('当前没有生效的数据源引用')).toBeVisible();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(modal.getByRole('button', { name: '返回修改' }));
  expect(modal.getByLabelText('限制内容')).toHaveValue(unknown);
  const typed = ' ' + supported + ' ';
  fireEvent.change(modal.getByLabelText('限制内容'), { target: { value: typed } });
  fireEvent.click(modal.getByRole('button', { name: '核对' }));
  await waitFor(() => expect(modal.getByText('问数支持此规则')).toBeVisible());
  expect(modal.getByText(supported, { selector: 'p' }).textContent).toBe(supported);
  expect(modal.queryByText('引用后将阻断适用用户的问数')).not.toBeInTheDocument();
  fireEvent.click(modal.getByRole('button', { name: '确认提交' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/access/rules',
      'POST',
      expect.objectContaining({ name: '业务限制', content: typed, reviewToken: 'second' }),
      'output-rules.create',
      expect.any(String),
    ),
  );
});

/**
 * 编辑失败保留输入，核对成功后展示按源聚合的真实个人和部门引用。
 */
it('编辑核对失败可重试，逐源明细不重复同一数据源', async () => {
  let attempts = 0;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/access/rules?'))
      return {
        items: [{ id: '9', name: '库存限制', content: '旧限制', version: 3 }],
        total: 1,
        pageNum: 1,
        pageSize: 10,
      };
    expect(path).toBe('/access/rules/9/impact-preview');
    if (++attempts === 1) throw new Error('核对暂不可用');
    if (attempts === 2) {
      // 旧接口只有汇总，不能当作未引用的有效核对。
      return {
        action: 'OUTPUT_RULE_EDIT',
        affected: [],
        changes: [],
        warnings: [],
        reviewToken: 'old',
      };
    }
    return {
      action: 'OUTPUT_RULE_EDIT',
      queryExecutable: false,
      warnings: ['此规则会阻断相应问数'],
      reviewToken: 'edited',
      affected: [
        { kind: '个人授权来源', count: 2 },
        { kind: '部门初始配置', count: 2 },
      ],
      changes: [],
      sources: [
        { source: { id: '1', name: '库存库' }, personalGrants: 2, departmentConfigurations: 1 },
        { source: { id: '2', name: '能耗库' }, personalGrants: 0, departmentConfigurations: 1 },
      ],
    } satisfies OutputRulePreview;
  });
  mount();
  fireEvent.click(await screen.findByRole('button', { name: '编辑' }));
  const modal = within(screen.getByRole('dialog'));
  fireEvent.change(modal.getByLabelText('限制内容'), { target: { value: '新限制' } });
  fireEvent.click(modal.getByRole('button', { name: '核对' }));
  await waitFor(() => expect(modal.getByText('核对暂不可用')).toBeVisible());
  expect(modal.queryByRole('button', { name: '确认提交' })).not.toBeInTheDocument();
  fireEvent.click(modal.getByRole('button', { name: '核对' }));
  await waitFor(() =>
    expect(modal.getByText('未取得问数支持情况和数据源引用，请重新核对')).toBeVisible(),
  );
  expect(modal.queryByRole('button', { name: '确认提交' })).not.toBeInTheDocument();
  fireEvent.click(modal.getByRole('button', { name: '核对' }));
  const scope = within(await modal.findByRole('region', { name: '当前引用的数据源' }));
  expect(scope.getByRole('row', { name: '库存库 2 1' })).toBeVisible();
  expect(scope.getByRole('row', { name: '能耗库 0 1' })).toBeVisible();
  expect(modal.getByText('旧限制', { selector: 'p' })).toBeVisible();
  expect(modal.getByText('新限制', { selector: 'p' })).toBeVisible();
});
