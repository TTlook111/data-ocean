import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, expect, it, vi } from 'vitest';
import { api } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import {
  GovernanceDependencyDialog,
  type Dependencies,
} from '../../../src/modules/governance/GovernanceDependencyDialog';

/**
 * 同名字段在不同对象下的稳定编号不同，选择时必须跟随真实对象。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

/**
 * 同一来源的两张可用表和一张已移除表。
 */
beforeEach(() => {
  vi.mocked(api).mockImplementation(async (url) => {
    if (url.includes('/columns?')) {
      const objectId = url.split('/objects/')[1].split('/')[0];
      return {
        items: [{ name: 'code', target: { objectId, kind: 'COLUMN', targetId: objectId + '0' } }],
      };
    }
    if (url.endsWith('/objects/9')) {
      // 当前选择在首屏以外，按稳定编号补查，不能按显示名猜表。
      return { qualifiedName: 'lookup', availability: 'AVAILABLE' };
    }
    return {
      page: {
        items: [
          { objectId: '1', availability: 'AVAILABLE', qualifiedName: 'archive' },
          { objectId: '2', availability: 'AVAILABLE', qualifiedName: 'sensor' },
          { objectId: '3', availability: 'REMOVED', qualifiedName: 'retired' },
        ],
      },
    };
  });
});

/**
 * 选择实际显示的下拉选项，不依赖不可见的缓存选项。
 */
async function choose(label: string, option: string) {
  fireEvent.mouseDown(screen.getByRole('combobox', { name: label }));
  const row = await screen.findByText(option, { selector: '.ant-select-item-option-content' });
  expect(screen.queryByText('retired')).toBeNull();
  fireEvent.click(row);
}

/**
 * 编辑副本不能改写调用方保留的原始依赖。
 */
function open(initial: Dependencies, relation: boolean) {
  const apply = vi.fn();
  const close = vi.fn();
  renderPage(
    <GovernanceDependencyDialog
      source="1"
      relation={relation}
      initial={initial}
      apply={apply}
      close={close}
    />,
    '/',
    ['governance.edit'],
  );
  return { apply, close };
}

/**
 * 修改字段所属对象后，未重新选择字段时不能加入旧列。
 */
it('更换指标依赖所属对象使未加入的旧字段失效', async () => {
  const { apply } = open({ pairs: [], fields: [] }, false);
  const add = screen.getByRole('button', { name: '加入依赖' });
  const confirm = screen.getByRole('button', { name: '应用至草稿' });
  expect(confirm).toBeDisabled();
  await choose('计算或筛选字段所属对象', 'archive');
  await choose('计算或筛选字段', 'code');
  expect(add).toBeEnabled();
  await choose('计算或筛选字段所属对象', 'sensor');
  expect(add).toBeDisabled();
  await choose('计算或筛选字段', 'code');
  fireEvent.click(add);
  const list = within(screen.getByLabelText('依赖字段'));
  expect(list.getByText('sensor.code')).toBeInTheDocument();
  fireEvent.click(confirm);
  expect(apply).toHaveBeenCalledWith({
    pairs: [],
    fields: [{ target: { objectId: '2', kind: 'COLUMN', targetId: '20' }, label: 'sensor.code' }],
  });
  fireEvent.click(list.getByText('移除'));
  await waitFor(() => expect(confirm).toBeDisabled());
});

/**
 * 连接字段对需要两端齐全，重选对象和移除行都不能把另一对的列带回来。
 */
it('重选左表时不允许保留上一张表的旧连接键', async () => {
  const left = {
    target: { kind: 'COLUMN' as const, objectId: '1', targetId: '10' },
    label: 'archive.code',
  };
  const right = {
    target: { kind: 'COLUMN' as const, objectId: '9', targetId: '90' },
    label: 'lookup.code',
  };
  const initial = { pairs: [{ left, right }], fields: [] };
  const { apply } = open(initial, true);
  const confirm = screen.getByRole('button', { name: '应用至草稿' });
  expect(confirm).toBeEnabled();
  await waitFor(() => expect(screen.getByRole('combobox', { name: '左侧字段 1' })).toBeEnabled());
  await waitFor(() => expect(screen.getByRole('combobox', { name: '右侧字段 1' })).toBeEnabled());
  expect(screen.getByText('lookup')).toBeVisible();
  await choose('左侧字段 1所属对象', 'sensor');
  expect(confirm).toBeDisabled();
  await choose('左侧字段 1', 'code');
  fireEvent.click(screen.getByText('添加字段对'));
  expect(confirm).toBeDisabled();
  fireEvent.click(screen.getByRole('button', { name: '移除字段对 2' }));
  fireEvent.click(confirm);
  expect(apply).toHaveBeenCalledWith({
    pairs: [
      {
        left: { target: { objectId: '2', kind: 'COLUMN', targetId: '20' }, label: 'sensor.code' },
        right,
      },
    ],
    fields: [],
  });
  expect(initial.pairs[0].left.label).toBe('archive.code');
});
