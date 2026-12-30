import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { api } from '../../../src/shared/api';
import { renderPage } from '../../helpers/renderPage';
import { DepartmentsPage } from '../../../src/modules/iam/DepartmentsPage';

/**
 * 使用实际树、成员表和部门操作菜单，只替换网络响应。
 */
vi.mock('../../../src/shared/api', async (original) => ({
  ...(await original<typeof import('../../../src/shared/api')>()),
  api: vi.fn(),
}));

/**
 * 两个子部门共用一个列表。故意让第一条编辑请求最后完成，模拟网络乱序。
 */
function openDepartmentTree(tab = 'children') {
  const children = ['销售部', '财务部'].map((name, index) => ({
    id: String(index + 2),
    name,
    code: 'D' + index,
    lifecycle: 'ENABLED',
    matched: true,
    version: 1,
    children: [],
  }));
  const root = { ...children[0], id: '1', name: '总部', children };
  let finish!: () => void;
  const pending = new Promise<void>((resolve) => {
    // 即使发起者取消，也允许模拟服务返回，以检查结果确实被丢弃。
    finish = resolve;
  });
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/iam/departments/tree')) {
      // 搜索总部不带出子部门，但子部门页签仍按真实组织关系返回。
      const term = new URL(path, 'http://localhost').searchParams.get('name');
      if (!term) return [root];
      return term === '总部' ? [{ ...root, children: [] }] : [];
    }
    if (path.includes('/children')) return { items: children, total: 2, pageNum: 1, pageSize: 10 };
    if (path.includes('/members')) return { items: [], total: 0, pageNum: 1, pageSize: 10 };
    if (path.includes('/user-options')) return [];
    if (path === '/iam/departments/2') await pending;
    return [root, ...children].find((item) => path.endsWith('/' + item.id));
  });
  renderPage(<DepartmentsPage />, '/iam/departments?department=1&tab=' + tab, [
    'departments.view',
    'departments.create',
    'departments.edit',
  ]);
  return finish;
}

/**
 * 通过子部门所在行的操作入口发起编辑。
 */
async function editChild(name: string) {
  const child = await screen.findByRole('button', { name });
  fireEvent.click(within(child.closest('tr')!).getByText('编辑部门'));
}

/**
 * 部门排序允许负数，但越过后端整数下界时不得自动改成边界值。
 */
it('同级排序超限保留原值，修正到下界后清除错误', async () => {
  openDepartmentTree();
  await editChild('财务部');
  const order = await screen.findByRole('spinbutton', { name: /同级排序/ });
  fireEvent.change(order, { target: { value: '-2147483649' } });
  fireEvent.blur(order);
  expect(order).toHaveDisplayValue('-2147483649');
  expect(await screen.findByText('请输入 -2147483648～2147483647 的整数')).toBeVisible();
  fireEvent.change(order, { target: { value: '-2147483648' } });
  await waitFor(() => expect(order).not.toHaveAttribute('aria-invalid', 'true'));
});

/**
 * 已开始填写第二个部门时，第一条响应不得替换弹窗或清空草稿。
 */
it('子部门编辑按最后一次点击生效', async () => {
  const finish = openDepartmentTree();
  await editChild('销售部');
  await editChild('财务部');
  const input = await screen.findByDisplayValue('财务部');
  fireEvent.change(input, { target: { value: '财务部草稿' } });
  await act(async () => finish());
  expect(screen.getByLabelText('部门名称')).toHaveValue('财务部草稿');
  expect(screen.getByLabelText('部门编号')).toHaveValue('D1');
});

/**
 * 后续搜索或切换工作区使旧的编辑请求失效，包括新条件依旧命中上级的情况。
 */
it.each(['无匹配', '总部', '成员', '新增部门'])(
  '编辑请求晚于%s返回时不再打开旧部门',
  async (action) => {
    const finish = openDepartmentTree();
    await editChild('销售部');
    if (action === '成员' || action === '新增部门') {
      // 切页或开始新任务后不可回到旧弹窗。
      fireEvent.click(screen.getByText(action));
    } else {
      // 搜索期间不依赖新结果是否仍包含原部门。
      fireEvent.change(screen.getByLabelText('搜索部门'), { target: { value: action } });
      await screen.findByText(action === '无匹配' ? '没有匹配的部门' : '部门操作');
    }
    await act(async () => finish());
    expect(screen.queryByDisplayValue('销售部')).toBeNull();
    if (action === '新增部门') {
      // 新表单仍为空，不会被早先的部门资料回填。
      expect(await screen.findByLabelText('部门名称')).toHaveValue('');
    } else {
      expect(screen.queryByRole('dialog')).toBeNull();
    }
  },
);

/**
 * 从右侧明确进入子部门时，解除挡住目标的树筛选。
 */
it('从筛选后的上级进入子部门立即展示目标', async () => {
  openDepartmentTree();
  const search = screen.getByLabelText('搜索部门');
  fireEvent.change(search, { target: { value: '总部' } });
  fireEvent.click(await screen.findByRole('button', { name: '财务部' }));
  await screen.findByRole('heading', { name: '财务部' });
  expect(search).toHaveValue('');
});

/**
 * 同一部门筛选返回后保留输入，切到其他部门才清除。
 */
it('搜索仍命中当前部门时保留未提交的成员条件', async () => {
  openDepartmentTree('members');
  fireEvent.change(await screen.findByLabelText('姓名'), { target: { value: '未提交' } });
  const search = screen.getByLabelText('搜索部门');
  fireEvent.change(search, { target: { value: '总部' } });
  await waitFor(() => expect(screen.queryByText('财务部')).toBeNull());
  expect(await screen.findByLabelText('姓名')).toHaveValue('未提交');
  fireEvent.change(search, { target: { value: '' } });
  fireEvent.click(await screen.findByText('财务部'));
  await screen.findByRole('heading', { name: '财务部' });
  expect(screen.getByLabelText('姓名')).toHaveValue('');
});

/**
 * 子部门命中时上级只是路径，零结果和非命中上级均不能继续操作旧部门。
 */
it('部门搜索只展示直接命中的当前部门，清空搜索恢复原选择', async () => {
  const child = { id: '2', name: '销售部', lifecycle: 'ENABLED', matched: true, children: [] };
  const root = { ...child, id: '1', name: '总部', children: [child] };
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/iam/departments/tree')) {
      // 服务端保留匹配部门的上级，并单独标记是否直接命中。
      const term = new URL(path, 'http://localhost').searchParams.get('name');
      if (!term) return [root];
      return term === '销售' ? [{ ...root, matched: false }] : [];
    }
    if (path.includes('/members')) return { items: [], total: 0, pageNum: 1, pageSize: 10 };
    return path.endsWith('/2') ? child : root;
  });
  renderPage(<DepartmentsPage />, '/iam/departments', ['departments.view', 'departments.edit']);
  await screen.findByRole('heading', { name: '总部' });
  const search = screen.getByLabelText('搜索部门');
  fireEvent.change(search, { target: { value: '不存在部门XYZ' } });
  await screen.findByText('没有匹配的部门');
  expect(screen.queryByRole('heading', { name: '总部' })).toBeNull();
  expect(screen.queryByText('部门操作')).toBeNull();
  expect(screen.queryByRole('tab', { name: '成员' })).toBeNull();

  // 清空后恢复原对象，有其他命中时等待用户明确选择。
  fireEvent.click(screen.getByText('清空条件'));
  expect(search).toHaveFocus();
  await screen.findByRole('heading', { name: '总部' });
  fireEvent.change(search, { target: { value: '销售' } });
  await screen.findByText('请选择部门');
  expect(screen.queryByText('部门操作')).toBeNull();
  fireEvent.click(screen.getByText('销售部'));
  await screen.findByRole('heading', { name: '销售部' });
  expect(screen.getByText('部门操作')).toBeVisible();
});

/**
 * 新条件还在读取或读取失败时，原缓存里的部门不能继续办理。
 */
it('部门树读取失败时隐藏旧详情，重试只按本次条件恢复', async () => {
  const department = { id: '1', name: '总部', lifecycle: 'ENABLED', matched: true, children: [] };
  let failed = false;
  vi.mocked(api).mockImplementation(async (path) => {
    if (path.startsWith('/iam/departments/tree')) {
      // 组织树首次读取成功，搜索第一次失败，重试重新命中原部门。
      if (path.includes('name=') && !failed) {
        failed = true;
        throw new Error('部门搜索失败');
      }
      return [department];
    }
    if (path.includes('/members')) return { items: [], total: 0, pageNum: 1, pageSize: 10 };
    return department;
  });
  renderPage(<DepartmentsPage />, '/iam/departments', ['departments.view', 'departments.edit']);
  await screen.findByText('部门操作');
  fireEvent.change(screen.getByLabelText('搜索部门'), { target: { value: '总部' } });
  expect(screen.queryByText('部门操作')).toBeNull();
  await screen.findByText('部门搜索失败');
  expect(screen.queryByText('没有匹配的部门')).toBeNull();
  expect(screen.queryByRole('heading', { name: '总部' })).toBeNull();
  fireEvent.click(screen.getByText('重新加载'));
  expect(await screen.findByText('部门操作')).toBeVisible();
});
