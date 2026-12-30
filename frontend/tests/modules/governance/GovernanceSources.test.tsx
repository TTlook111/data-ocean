import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, mutation } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { GovernanceNoteMapping } from '../../../src/modules/governance/GovernanceNoteMapping';
import {
  GovernanceNotePicker,
  GovernanceSourceDrawer,
} from '../../../src/modules/governance/GovernanceSources';

/**
 * 保留实际的资料选择、修订定位和弹窗，仅替换远程响应。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
  mutation: vi.fn(),
}));

// 同一份资料既有正文也有两个附件，只有被引用的原件应显示确切位置。
const content = {
  title: '采集说明',
  revisionId: '31',
  revision: 3,
  body: '📌按日登记',
  attachments: [
    { id: '41', name: '设备清单.xlsx' },
    { id: '42', name: '范围.csv' },
  ],
};

/**
 * 避免跨场景使用已失效的资料权限和响应。
 */
afterEach(() => {
  vi.mocked(api).mockReset();
  vi.mocked(mutation).mockReset();
});

/**
 * 从可见下拉选项操作，不使用控件生成的内部编号。
 */
async function select(label: string, name: string) {
  fireEvent.mouseDown(screen.getByRole('combobox', { name: label }));
  fireEvent.click(await screen.findByText(name, { selector: '.ant-select-item-option-content' }));
}

/**
 * 同一资料的正文与附件可分别选择，提交的 UTF-16 位置覆盖整个正文，换资料时清空上次选择。
 */
it('引用精确修订和原件，跳转其他资料不能沿用之前的勾选', async () => {
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/business-notes?'))
      return {
        items: [
          { id: '3', title: '采集说明' },
          { id: '4', title: '区域口径' },
        ],
      };
    return {
      content: path.endsWith('/3')
        ? content
        : { ...content, revisionId: '51', title: '区域口径', attachments: [] },
    };
  });
  const apply = vi.fn();
  renderPage(
    <GovernanceNotePicker
      source="1"
      fields={[{ key: 'meaning', label: '业务含义' }]}
      apply={apply}
      close={vi.fn()}
    />,
    '/',
    ['business-notes.view'],
  );
  const add = screen.getByRole('button', { name: '添加引用' });
  expect(add).toBeDisabled();
  await select('企业业务说明', '采集说明');
  fireEvent.click(await screen.findByRole('checkbox', { name: '正文' }));
  fireEvent.click(screen.getByRole('checkbox', { name: '范围.csv' }));
  fireEvent.click(add);
  expect(apply).toHaveBeenCalledWith(
    [
      {
        noteId: '3',
        revisionId: '31',
        contentPath: 'meaning',
        location: { section: 'BODY', start: 0, end: 6 },
      },
      {
        noteId: '3',
        revisionId: '31',
        contentPath: 'meaning',
        attachmentId: '42',
        location: { section: 'ATTACHMENT' },
      },
    ],
    '采集说明',
    3,
  );
  await select('企业业务说明', '区域口径');
  await screen.findByRole('checkbox', { name: '正文' });
  expect(add).toBeDisabled();
  expect(screen.queryByText('范围.csv')).toBeNull();
});

/**
 * 附件链接指向引文原版，不用最新修订替代。
 */
it('资料抽屉回看原版并只标记选定附件的定位', async () => {
  vi.mocked(api).mockResolvedValue({ content });
  renderPage(
    <GovernanceSourceDrawer
      source="1"
      close={vi.fn()}
      peek={{ kind: 'note', id: '3', revision: 3, attachmentId: '41', section: 'XLSX_CELL:2:B6' }}
    />,
    '/',
    ['business-notes.view'],
  );
  const link = await screen.findByRole('link', { name: '设备清单.xlsx' });
  expect(api).toHaveBeenCalledWith('/business-notes/3?revision=3');
  expect(link).toHaveAttribute('href', '/api/v1/business-notes/3/revisions/3/files/41');
  expect(link.parentElement).toHaveTextContent('工作表 2 / B6');
  expect(screen.getByRole('link', { name: '范围.csv' }).parentElement).not.toHaveTextContent(
    '工作表',
  );
});

/**
 * 结构变化中的零和空值含义不同，真实核实依据不应丢失。
 */
it('结构核实抽屉保留零值、空值及原始核实说明', async () => {
  vi.mocked(api).mockResolvedValue({
    target: '采集表.计量值',
    before: null,
    after: 0,
    factState: 'CONFIRMED',
    latestReview: { evidenceText: '源结构已复核' },
  });
  renderPage(
    <GovernanceSourceDrawer source="1" peek={{ kind: 'change', id: '8' }} close={vi.fn()} />,
    '/',
    ['collections.view'],
  );
  await screen.findByText('源结构已复核');
  expect(api).toHaveBeenCalledWith('/datasources/1/changes/8');
  expect(screen.getByText('0')).toBeInTheDocument();
  expect(screen.getByText('—')).toBeInTheDocument();
  expect(screen.getByText('已确认')).toBeInTheDocument();
});

/**
 * 待定位的资料选择器只接受当前来源的可用表。
 */
function mapping(rights: string[]) {
  const open = vi.fn();
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.includes('/unmapped-note-changes?'))
      return {
        items: [
          {
            id: '50',
            version: 3,
            occurredAt: '2026-11-01T00:00:00Z',
            origin: { noteId: '3', noteTitle: '采集说明', beforeRevision: 2, afterRevision: 3 },
          },
        ],
        total: 1,
      };
    if (path.includes('/objects?'))
      return {
        page: {
          items: [
            { objectId: '9', qualifiedName: 'station', availability: 'AVAILABLE' },
            { objectId: '8', qualifiedName: 'old', availability: 'REMOVED' },
          ],
        },
      };
    if (path.includes('/columns?'))
      return {
        items: [{ target: { objectId: '9', kind: 'COLUMN', targetId: '11' }, name: 'station_no' }],
      };
    if (path.startsWith('/business-notes/')) return { content };
    throw new Error('未声明的资料查询');
  });
  renderPage(<GovernanceNoteMapping source="1" open={open} />, '/', rights);
  return open;
}

/**
 * 撤权后的缓存即使仍带有先前的原文信息，也不允许透露标题或查看入口。
 */
it('资料查看权已撤销时隐藏旧缓存里的原文定位', async () => {
  mapping(['governance.edit']);
  await screen.findByLabelText('待定位资料');
  expect(screen.queryByText('查看原文')).toBeNull();
  expect(screen.queryByText('关联条目')).toBeNull();
  expect(screen.queryByText('采集说明')).toBeNull();
});

/**
 * 确认前去重并按实际版本提交，处理中不允许关闭窗口或更改范围。
 */
it('关联只处理选定条目且等待已受理回执再跳转', async () => {
  let done!: (value: { targetId: string }) => void;
  const pending = new Promise<{ targetId: string }>((resolve) => {
    done = resolve;
  });
  vi.mocked(mutation).mockReturnValue(pending);
  const open = mapping(['governance.edit', 'business-notes.view']);
  fireEvent.click(await screen.findByText('关联条目'));
  await select('治理对象', 'station');
  await select('表说明或字段', 'station_no');
  fireEvent.click(screen.getByText('加入关联'));
  const selected = within(screen.getByLabelText('已选关联条目'));
  expect(selected.getByText('station / station_no')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: '确认关联' }));
  await waitFor(() =>
    expect(mutation).toHaveBeenCalledWith(
      '/governance/sources/1/unmapped-note-changes/50/targets',
      'POST',
      { expectedVersion: 3, targets: [{ objectId: '9', kind: 'COLUMN', targetId: '11' }] },
      'governance.edit',
      expect.any(String),
    ),
  );
  expect(screen.getByRole('button', { name: '取消' })).toBeDisabled();
  expect(screen.getByRole('combobox', { name: '治理对象' })).toBeDisabled();
  expect(open).not.toHaveBeenCalled();
  await act(async () => {
    done({ targetId: '50' });
    await pending;
  });
  await waitFor(() =>
    expect(open).toHaveBeenCalledWith({ objectId: '9', kind: 'COLUMN', targetId: '11' }),
  );
  expect(mutation).toHaveBeenCalledOnce();
});
