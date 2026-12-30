import { App, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { controlAccessibility } from '../../../src/shared/controlAccessibility';
import { GovernanceDiscoveryPanel } from '../../../src/modules/governance/GovernanceDiscoveryPanel';

// 组件测试用合成响应覆盖人审操作，避免在网络故障时将模型替身写入平台。
vi.mock('../../../src/shared/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));
vi.mock('../../../src/shared/session', () => ({
  useSession: () => ({}),
  allowed: () => true,
}));

/**
 * 分开核对两个页签的真实表单行为，运行只使用合成响应。
 */
it.each([
  ['RELATION', '关联', undefined],
  ['METRIC', '指标', 'DISTINCT'],
  ['METRIC', '指标', 'UNVERIFIED'],
] as const)(
  '在%s页签回读依据并明确提交人工确认',
  async (kind, label, metricCheck) => {
    const path = '/governance/sources/2/objects/1/candidates';
    let exists = false;
    let reviewed = false;
    const definition = {
      name: '合成候选',
      meaning: '测试口径',
      rule: kind === 'METRIC' ? 'COUNT(DISTINCT products.product_id)' : '基于 products.product_id',
      usage: '合成源',
      pairs: [],
      metricRules:
        kind === 'METRIC'
          ? {
              dateMode: 'NONE',
              grain: '每件产品',
              dimensionFieldIds: ['2'],
              fixedFilters: [{ fieldId: '2', value: '23' }],
              unitMode: 'FIXED',
              unit: '件',
            }
          : undefined,
    };
    vi.mocked(mutation).mockImplementation(async () => {
      // 模拟持久任务受理，下次任务查询回读实际终态。
      exists = true;
      return { requestId: 'fixture-run' };
    });
    vi.mocked(api).mockImplementation(async (url, options) => {
      // 区分实际候选、模型任务和资料原文入口。
      if (url.endsWith('/generations/fixture-run')) return { state: 'SUCCEEDED' };
      if (url.startsWith('/business-notes/9?')) {
        return {
          content: { title: '合成业务资料', revision: 1, body: '明确的测试定义', attachments: [] },
        };
      }
      if (url === path + '/1' && options?.method === 'PUT') {
        // 确认必须明确由人工按钮触发并带回原有并发版本。
        expect(options.body).toMatchObject({
          name: '人工核对候选',
          action: 'CONFIRM',
          version: 1,
          rule: definition.rule,
        });
        if (kind === 'METRIC') {
          // 人审提交带上用户修改后的固定值，日期和单位保留已核对选择。
          expect(options.body).toMatchObject({
            metricRules: {
              dateMode: 'NONE',
              grain: '每件产品',
              dimensionFieldIds: ['2'],
              fixedFilters: [{ fieldId: '2', value: '24' }],
              unitMode: 'FIXED',
              unit: '件',
            },
          });
        }
        reviewed = true;
        return { state: 'CONFIRMED' };
      }
      if (!url.startsWith(path + '?')) throw Error('不属于当前测试的接口');
      return {
        pageNum: 1,
        total: exists ? 1 : 0,
        items: exists
          ? [
              {
                id: '1',
                version: reviewed ? 2 : 1,
                state: reviewed ? 'CONFIRMED' : 'CANDIDATE',
                snapshotId: '15',
                definition: reviewed ? { ...definition, name: '人工核对候选' } : definition,
                basis: {
                  foreignKey: kind === 'RELATION',
                  metricCheck,
                  structures: [
                    {
                      fieldId: '2',
                      objectId: '1',
                      objectRevision: '4',
                      fieldRevision: '8',
                      label: 'products.product_id',
                      type: 'bigint',
                    },
                    // 指标多于预览上限时，末项仍可在完整快照中核对。
                    ...Array.from({ length: kind === 'METRIC' ? 6 : 1 }, (_, index) => ({
                      fieldId: String(index + 3),
                      objectId: '1',
                      objectRevision: '4',
                      fieldRevision: '8',
                      label: `products.extra_${index + 1}`,
                      type: 'varchar(30)',
                    })),
                  ],
                  notes: [{ noteId: '9', revisionId: '10', revision: 1, title: '合成业务资料' }],
                },
              },
            ]
          : [],
      };
    });
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const router = createMemoryRouter([
      {
        path: '/',
        element: <GovernanceDiscoveryPanel kind={kind} path={path} source="2" />,
      },
    ]);
    render(
      <ConfigProvider {...controlAccessibility} locale={zhCN} theme={{ token: { motion: false } }}>
        <App>
          <QueryClientProvider client={client}>
            <RouterProvider router={router} />
          </QueryClientProvider>
        </App>
      </ConfigProvider>,
    );
    fireEvent.click(await screen.findByRole('button', { name: '发现 AI ' + label }));
    expect(await screen.findByText('待确认')).toBeVisible();
    if (metricCheck) {
      // 核对完整判重与待核实的明确状态，均保留原有人工确认流程。
      expect(
        screen.getByText(metricCheck === 'DISTINCT' ? '发现时无重复' : '发现时判重待核实'),
      ).toBeVisible();
    }
    const evidence = within(screen.getByRole('region', { name: '候选依据' }));
    const summary = within(evidence.getByRole('table', { name: '结构依据字段' }));
    expect(summary.getByRole('rowheader', { name: 'products.product_id' })).toBeVisible();
    expect(summary.getByRole('cell', { name: 'bigint' })).toBeVisible();
    expect(summary.getAllByRole('row')).toHaveLength(kind === 'METRIC' ? 7 : 3);
    expect(evidence.queryByText(/对象修订/)).not.toBeInTheDocument();
    expect(Boolean(evidence.queryByText('采集外键'))).toBe(kind === 'RELATION');
    fireEvent.click(evidence.getByRole('button', { name: /查看结构快照/ }));
    const snapshot = within(await screen.findByRole('dialog', { name: '结构快照' }));
    expect(await snapshot.findByText('products.product_id')).toBeVisible();
    expect(snapshot.getByText('采集快照')).toBeVisible();
    expect(snapshot.getByText('15')).toBeVisible();
    expect(snapshot.getByText('bigint · 对象修订 4 · 字段修订 8')).toBeVisible();
    if (kind === 'METRIC') {
      expect(summary.queryByText('products.extra_6')).not.toBeInTheDocument();
      expect(snapshot.getByText('products.extra_6')).toBeVisible();
    }
    fireEvent.click(snapshot.getByRole('button', { name: '关闭' }));
    fireEvent.click(screen.getByRole('button', { name: '合成业务资料 · 第 1 版' }));
    expect(await screen.findByText('明确的测试定义')).toBeVisible();
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: '关闭' }));
    fireEvent.change(screen.getByLabelText(label + '名称'), { target: { value: '人工核对候选' } });
    if (kind === 'METRIC') {
      // 核对正文和执行口径绑定的真实输入，避免只断言界面上存在说明文字。
      for (const name of ['指标名称', '指标含义', '计算公式', '适用范围与例外', '统一单位']) {
        // 单行与多行输入都应由可见标签定位。
        expect(screen.getByRole('textbox', { name })).toBe(screen.getByLabelText(name));
      }
      for (const name of [
        '分组范围',
        '可分组字段',
        '业务日期',
        '固定筛选',
        '筛选字段 1',
        '必须指定单值的筛选字段',
        '单位或币种',
      ]) {
        // 下拉框的标签应关联可交互输入，不落在外层容器上。
        expect(screen.getByRole('combobox', { name })).toBe(screen.getByLabelText(name));
      }
      expect(screen.getByRole('checkbox', { name: '设为适用条件下的默认口径' })).toBeEnabled();

      // 保留首行原值，用第三行的独立取值验证删除中间行后的重排。
      const addFilter = screen.getByRole('button', { name: '添加条件' });
      fireEvent.click(addFilter);
      fireEvent.click(addFilter);
      expect(screen.getByRole('button', { name: '移除筛选条件 1' })).toBeEnabled();
      fireEvent.change(screen.getByRole('textbox', { name: '必须等于 3' }), {
        target: { value: '保留值' },
      });
      fireEvent.click(screen.getByRole('button', { name: '移除筛选条件 2' }));

      // 原第三行的字段、取值和移除入口应同步改用第二行的名称。
      expect(screen.queryByRole('button', { name: '移除筛选条件 3' })).toBeNull();
      expect(screen.getByRole('combobox', { name: '筛选字段 2' })).toBeEnabled();
      expect(screen.getByRole('textbox', { name: '必须等于 2' })).toHaveValue('保留值');
      fireEvent.click(screen.getByRole('button', { name: '移除筛选条件 2' }));
      expect(screen.queryByRole('textbox', { name: '必须等于 2' })).toBeNull();

      // AI 带入的源值可以在原表单中核对和改正。
      const filter = screen.getByRole('textbox', { name: '必须等于 1' });
      expect(filter).toHaveValue('23');
      fireEvent.change(filter, { target: { value: '24' } });
    }
    fireEvent.click(screen.getByRole('button', { name: '确认治理' }));
    await waitFor(() => expect(reviewed).toBe(true));
    expect(await screen.findByText('已确认')).toBeVisible();
  },
  15000,
);
