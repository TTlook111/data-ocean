import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { RecordTable } from '../../src/shared/RecordTable';
import { ApiError } from '../../src/shared/api';

/**
 * 验证失败与空结果仍保留列表结构，避免正常空态掩盖查询故障。
 */
describe('列表结果状态', () => {
  /**
   * 新条件的结果到达前，在固定的表体里明确等待，响应空数组后才给出无匹配反馈。
   */
  it('从等待切换到无匹配时保留表头和分页', () => {
    const columns = [{ title: '姓名', dataIndex: 'name' }];
    const pagination = { total: 0 };
    const reset = vi.fn();
    const { rerender } = render(
      <RecordTable columns={columns} filtered loading onReset={reset} pagination={pagination} />,
    );
    expect(screen.getByRole('status')).toHaveTextContent('正在加载');
    expect(screen.queryByText('正在读取记录')).not.toBeInTheDocument();
    expect(screen.queryByText('没有匹配的记录')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '清空条件' })).not.toBeInTheDocument();
    const heading = screen.getByRole('columnheader', { name: '姓名' });
    const footer = screen.getByLabelText('结果分页');

    // 完成的是同一次筛选，表头和页脚沿用各自的位置。
    rerender(
      <RecordTable
        columns={columns}
        dataSource={[]}
        filtered
        onReset={reset}
        pagination={pagination}
      />,
    );
    expect(screen.getByText('没有匹配的记录')).toBeVisible();
    expect(screen.getByRole('columnheader', { name: '姓名' })).toBe(heading);
    expect(screen.getByLabelText('结果分页')).toBe(footer);
  });

  /**
   * 权限拒绝不能通过列名或零计数冒充普通空结果。
   */
  it('无权时不展示受限列或记录总数', () => {
    render(
      <RecordTable
        columns={[{ title: '姓名', dataIndex: 'name' }]}
        dataSource={[]}
        error={new ApiError(403001, '无权查看')}
        pagination={{ total: 0 }}
      />,
    );
    expect(screen.queryByRole('columnheader', { name: '姓名' })).not.toBeInTheDocument();
    expect(screen.queryByText('共 0 条')).not.toBeInTheDocument();
    expect(screen.getByText('当前无权查看这些记录')).toBeVisible();
  });

  /**
   * 查询失败时保留表头并提供原查询重试。
   */
  it('失败时保留表头和重试入口', () => {
    const retry = vi.fn();
    render(
      <RecordTable
        columns={[{ title: '姓名', dataIndex: 'name' }]}
        dataSource={[]}
        error={new Error('查询暂时失败')}
        retry={retry}
        pagination={{ total: 0 }}
      />,
    );
    expect(screen.getByRole('columnheader', { name: '姓名' })).toBeVisible();
    expect(screen.getByText('查询暂时失败')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /重新加载/ }));
    expect(retry).toHaveBeenCalledOnce();
  });

  /**
   * 条件无匹配时直接提供重置入口，且与真实无记录区分。
   */
  it('无匹配时可清空条件并保留表头', () => {
    const reset = vi.fn();
    render(
      <RecordTable
        columns={[{ title: '姓名', dataIndex: 'name' }]}
        dataSource={[]}
        filtered
        onReset={reset}
        pagination={{ total: 0 }}
      />,
    );
    expect(screen.getByRole('columnheader', { name: '姓名' })).toBeVisible();
    expect(screen.getByText('没有匹配的记录')).toBeVisible();
    expect(screen.getByLabelText('结果分页').querySelector('.ant-pagination')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /清空条件/ }));
    expect(reset).toHaveBeenCalledOnce();
  });

  /**
   * 结果减少后将越界页码校正到实际末页。
   */
  it('结果减少后回到有效末页', () => {
    const change = vi.fn();
    render(
      <RecordTable
        columns={[{ title: '姓名', dataIndex: 'name' }]}
        dataSource={[]}
        pagination={{ current: 3, pageSize: 10, total: 11, onChange: change }}
      />,
    );
    expect(change).toHaveBeenCalledWith(2, 10);
  });

  /**
   * 操作列固定后必须还能完整阅读数据列，缩窄时保留全部列与操作入口。
   */
  it.each([
    [346, false, 760, false],
    [450, false, 760, true],
    [620, false, 760, true],
    [620, true, 760, false],
    [650, true, 760, true],
    // 指定更宽的滚动区域时，按伸缩后的列宽核对相同临界值。
    [650, true, 840, false],
  ] as const)(
    '表体 %ipx、首列固定 %s、表宽 %ipx 时核对两侧固定状态',
    (width, fixName, tableWidth, pinned) => {
      const geometry = vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(width);
      try {
        // 覆盖普通列表和反馈队列中首列既参与伸缩又靠左固定的场景。
        render(
          <RecordTable
            rowKey="name"
            flexibleColumns={fixName ? [0, 1] : undefined}
            scroll={{ x: tableWidth }}
            columns={[
              { title: '姓名', dataIndex: 'name', width: 210, fixed: fixName ? 'left' : undefined },
              { title: '部门', dataIndex: 'department', width: 200 },
              { title: '状态', dataIndex: 'status', width: 110 },
              { title: '操作', dataIndex: 'action', width: 240, fixed: 'right' },
            ]}
            dataSource={[
              { name: '测试人员', department: '财务部', status: '正常', action: '分配角色' },
            ]}
            pagination={{ total: 1, onChange: vi.fn() }}
          />,
        );
        const name = screen.getByText('测试人员').closest('td');
        const action = screen.getByText('分配角色').closest('td');
        expect(name?.classList.contains('ant-table-cell-fix-start')).toBe(fixName && pinned);
        expect(action?.classList.contains('ant-table-cell-fix-end')).toBe(pinned);
      } finally {
        // 恢复其他表格场景的真实测量入口。
        geometry.mockRestore();
      }
    },
  );

  /**
   * 大量页和不同容器宽度都通过页码控制翻页，避免快速输入悄悄恢复。
   */
  it.each([1200, 620])('宽度 %ipx 时翻页不显示页码输入', (width) => {
    const geometry = vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(width);
    const change = vi.fn();
    try {
      // 固定宽度仅用于进入两种组件分支，实际排版由浏览器核对。
      render(
        <RecordTable
          columns={[{ title: '姓名', dataIndex: 'name' }]}
          dataSource={[]}
          pagination={{ current: 1, pageSize: 10, total: 100, onChange: change }}
        />,
      );
      const footer = screen.getByLabelText('结果分页');
      expect(footer.querySelector('.ant-pagination input')).toBeNull();
      const next = footer.querySelector('.ant-pagination-next button');
      expect(next).not.toBeNull();
      fireEvent.click(next!);
      expect(change).toHaveBeenCalledWith(2, 10);
    } finally {
      // 只影响本用例的布局分支。
      geometry.mockRestore();
    }
  });
});
