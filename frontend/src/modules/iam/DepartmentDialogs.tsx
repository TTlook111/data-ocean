import { Alert, Checkbox, Form, Input, Modal, Select } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { ApartmentOutlined } from '@ant-design/icons';
import { selectSearchIcon } from '../../shared/controlAccessibility';
import { IntegerField } from '../../shared/IntegerField';
import { api, queryString } from '../../shared/api';
import { ReviewDialog } from '../../shared/ReviewDialog';
import { useFormClose } from '../../shared/useFormClose';
import { useReturnFocus } from '../../shared/useReturnFocus';
import { applyFormError } from '../../shared/formErrors';
import { OperationContext } from '../../shared/OperationContext';
import { Status } from '../../shared/Records';
import type { ReviewSubmission } from '../../shared/ReviewDialog';
import type { Page, Preview } from '../../shared/contracts';
import type { Department, DepartmentForm, DepartmentMember, Person } from './types';

/**
 * 为父节点和迁移目标展开现有组织树，保留稳定 ID 和实际版本。
 */
export function flattenDepartments(nodes: Department[]): Department[] {
  return nodes.flatMap((node) => [node, ...flattenDepartments(node.children ?? [])]);
}

/**
 * 部门新增和编辑共用完整资料表单，负责人以人员 ID 提交。
 */
export function DepartmentEditor({
  department,
  parentId,
  tree,
  close,
  created,
}: {
  /** 待编辑部门，新建时为空。 */
  department: Department | null;
  /** 创建时预选的上级部门。 */
  parentId?: string;
  /** 用于核对层级和选择上级的部门树。 */
  tree: Department[];
  /** 退出部门编辑。 */
  close: () => void;
  /** 新增成功后定位到该部门，编辑与取消不切换当前组织。 */
  created?: (id: string) => void;
}) {
  useReturnFocus();

  const [form] = Form.useForm<DepartmentForm>();

  const [review, setReview] = useState<ReviewSubmission | null>(null);

  const [error, setError] = useState<string | null>(null);

  const [busy, setBusy] = useState(false);

  const requestClose = useFormClose(form, close, busy);

  const [search, setSearch] = useState('');

  const managers = useQuery({
    queryKey: ['department-managers', search],
    queryFn: () =>
      api<Person[]>(
        `/iam/user-options?${queryString({ purpose: 'DEPARTMENT_MANAGER', q: search })}`,
      ),
  });

  const unavailable = new Set(
    department
      ? flattenDepartments([
          tree
            .flatMap((root) => flattenDepartments([root]))
            .find((item) => item.id === department.id)!,
        ]).map((item) => item.id)
      : [],
  );

  /**
   * 新增和编辑分别调用明确契约，核对前统一可空引用和字符串。
   */
  async function prepare(values: DepartmentForm) {
    setBusy(true);
    setError(null);
    try {
      const proposal = {
        ...values,
        name: values.name.trim(),
        code: values.code.trim(),
        parentId: values.parentId ?? null,
        managerUserId: values.managerUserId ?? null,
        note: values.note?.trim() || null,
        sortOrder: values.sortOrder ?? 0,
      };

      const preview = await api<Preview>(
        department
          ? `/iam/departments/${department.id}/impact-preview`
          : '/iam/departments/impact-preview',
        {
          method: 'POST',
          body: department
            ? { action: 'UPDATE', expectedVersion: department.version, proposal }
            : { proposal },
        },
      );
      setReview({
        title: department ? `核对部门：${department.name}` : '核对新增部门',
        preview,
        path: department ? `/iam/departments/${department.id}` : '/iam/departments',
        method: department ? 'PUT' : 'POST',
        operation: department ? 'departments.edit' : 'departments.create',
        body: department ? { ...proposal, expectedVersion: department.version } : proposal,
        done: (id) => {
          // 创建后回看新部门，避免仍停留在旧部门而找不到刚完成的记录。
          close();
          if (!department) created?.(id);
        },
      });
    } catch (failure) {
      // 编号冲突定位到编号输入，不清空部门资料或归属选择。
      setError(applyFormError(form, failure, { 409103: 'code' }));
    } finally {
      setBusy(false);
    }
  }

  // 基本资料与上级关系放在同一个表单中，取消不改变组织。
  return (
    <>
      <Modal
        centered
        open={!review}
        title={department ? '编辑部门' : '新增部门'}
        onCancel={requestClose}
        onOk={() => form.submit()}
        okText="核对并保存"
        confirmLoading={busy}
        closable={!busy}
        cancelButtonProps={{ disabled: busy }}
        width={620}
        mask={{ closable: false }}
      >
        {(error || managers.error) && (
          <Alert
            type="error"
            title={error ?? managers.error?.message}
            showIcon
            className="form-alert"
          />
        )}
        <Form
          name="department-editor"
          form={form}
          layout="vertical"
          onFinish={prepare}
          disabled={busy}
          onValuesChange={() => setError(null)}
          scrollToFirstError={{ focus: true }}
          initialValues={{
            ...department,
            parentId: department?.parent?.id ?? parentId ?? null,
            managerUserId: department?.manager?.id ?? null,
            sortOrder: department?.sortOrder ?? 0,
          }}
        >
          <div className="form-grid">
            <Form.Item
              name="name"
              label="部门名称"
              rules={[{ required: true, whitespace: true, message: '请输入部门名称' }, { max: 80 }]}
            >
              <Input autoFocus />
            </Form.Item>
            <Form.Item
              name="code"
              label="部门编号"
              rules={[{ required: true, whitespace: true, message: '请输入部门编号' }, { max: 64 }]}
            >
              <Input />
            </Form.Item>
          </div>
          <Form.Item name="parentId" label="上级部门">
            <Select
              allowClear
              showSearch={{ searchIcon: selectSearchIcon }}
              optionFilterProp="label"
              options={flattenDepartments(tree).map((item) => ({
                value: item.id,
                label: item.name,
                disabled: unavailable.has(item.id) || item.lifecycle === 'ARCHIVED',
              }))}
            />
          </Form.Item>
          <Form.Item name="managerUserId" label="负责人">
            <Select
              allowClear
              showSearch={{ searchIcon: selectSearchIcon }}
              filterOption={false}
              onSearch={setSearch}
              options={[
                ...(managers.data ?? []),
                ...(department?.manager &&
                !managers.data?.some((item) => item.id === department.manager!.id)
                  ? [department.manager]
                  : []),
              ].map((item) => ({
                value: item.id,
                label: `${item.displayName}（${item.username}）`,
              }))}
            />
          </Form.Item>
          <IntegerField
            name="sortOrder"
            label="同级排序"
            min={-2147483648}
            max={2147483647}
            required
          />
          <Form.Item name="note" label="说明" rules={[{ max: 300 }]}>
            <Input.TextArea rows={3} maxLength={300} showCount />
          </Form.Item>
        </Form>
      </Modal>
      {review && <ReviewDialog submission={review} close={() => setReview(null)} />}
    </>
  );
}

/**
 * 批量成员、迁移和生命周期动作保留部门上下文，统一核对后提交。
 */
export function DepartmentAction({
  department,
  action,
  tree,
  member,
  close,
}: {
  /** 本次变更所属的部门。 */
  department: Department;
  /** 要核对影响的组织操作。 */
  action: string;
  /** 用于选择调整目标的部门树。 */
  tree: Department[];
  /** 本次涉及的人员及所属关系。 */
  member?: DepartmentMember;
  /** 取消操作并回到当前部门。 */
  close: () => void;
}) {
  useReturnFocus();

  const [form] = Form.useForm();

  const [review, setReview] = useState<ReviewSubmission | null>(null);

  const [error, setError] = useState<string | null>(null);

  const [busy, setBusy] = useState(false);

  const requestClose = useFormClose(form, close, busy);

  const [search, setSearch] = useState('');

  const choices = useQuery({
    queryKey: ['member-add', department.id, search],
    queryFn: () =>
      api<Person[]>(
        `/iam/user-options?${queryString({ purpose: 'MEMBER_ADD', departmentId: department.id, q: search })}`,
      ),
    enabled: action === 'secondary-members',
  });

  const [selectedPeople, setSelectedPeople] = useState<Person[]>([]);

  const currentNode = flattenDepartments(tree).find((item) => item.id === department.id);

  const excluded = new Set(
    currentNode ? flattenDepartments([currentNode]).map((item) => item.id) : [department.id],
  );

  const destinations = flattenDepartments(tree).filter(
    (item) => item.lifecycle === 'ENABLED' && !excluded.has(item.id),
  );

  const titles: Record<string, string> = {
    'secondary-members': '加入兼任成员',
    'member-transfers': '迁移全部直属成员',
    'child-transfers': '迁移全部直属子部门',
    end: '移出兼任',
    disable: '停用部门',
    enable: '复核并恢复部门',
    archive: '归档部门',
  };

  // 部门名称、状态和直属成员事实归入对象摘要，正文只保留本次办理输入。
  const targetContext = (
    <OperationContext
      icon={<ApartmentOutlined />}
      title={department.name}
      warning={
        action === 'disable'
          ? '停用后，该部门不能用于新的人员归属配置。'
          : action === 'archive'
            ? '归档后仅保留历史信息，不再参与组织配置。'
            : undefined
      }
    >
      <Status value={department.lifecycle} />
      <span>{department.code}</span>
      <span>直属 {department.directMemberCount} 人</span>
    </OperationContext>
  );
  const reasonLabel =
    action === 'disable'
      ? '停用原因'
      : action === 'archive'
        ? '归档原因'
        : action === 'enable'
          ? '恢复原因'
          : '操作原因';

  /**
   * 完整读取直属成员的全部分页，避免把当前页误作整批集合。
   */
  async function allDirectMembers() {
    const people = new Map<string, number>();
    let pageNum = 1;
    let total: number | undefined;
    do {
      const page = await api<Page<Person>>(
        `/iam/departments/${department.id}/members?${queryString({ includeDescendants: false, pageNum, pageSize: 100 })}`,
      );
      // 跨页增删或重排会产生空页或重复人员，不能拿部分成员进入整批核对。
      total ??= page.total;
      if (
        !Number.isSafeInteger(total) ||
        page.pageNum !== pageNum ||
        page.total !== total ||
        people.size + page.items.length > total ||
        (!page.items.length && people.size < total)
      ) {
        throw new Error('成员列表已变化，请重新核对');
      }
      for (const person of page.items) {
        if (people.has(person.id)) throw new Error('成员列表已变化，请重新核对');
        people.set(person.id, person.version);
      }
      pageNum++;
    } while (people.size < total);
    return Array.from(people, ([userId, version]) => ({ userId, version }));
  }

  /**
   * 构造完整集合及目标版本，预览与提交保持同一份提案。
   */
  async function prepare(values: {
    /** 本次组织调整的业务原因。 */
    reason: string;
    /** 变更后接收成员或层级的部门。 */
    destinationId?: string;
    /** 需要一起调整的成员编号。 */
    memberIds?: string[];
    /** 是否已核对实际受影响的人员。 */
    reviewedMembers?: boolean;
  }) {
    setBusy(true);
    setError(null);
    try {
      const reason = values.reason.trim();

      const target = destinations.find((item) => item.id === values.destinationId);

      const destination = target ? { id: target.id, version: target.version } : undefined;

      let proposal: object = { reason };

      let code = action.toUpperCase();
      if (action === 'secondary-members') {
        proposal = {
          reason,
          members: selectedPeople.map((person) => ({ userId: person.id, version: person.version })),
        };
        code = 'ADD_SECONDARY';
      } else if (action === 'end') {
        proposal = {
          reason,
          membershipId: member!.relation.id,
          userExpectedVersion: member!.person.version,
        };
        code = 'END_MEMBERSHIP';
      } else if (action === 'member-transfers') {
        proposal = { reason, destination, members: await allDirectMembers() };
        code = 'MOVE_MEMBERS';
      } else if (action === 'child-transfers') {
        proposal = {
          reason,
          destination,
          children: (currentNode?.children ?? [])
            .filter((item) => item.lifecycle !== 'ARCHIVED')
            .map((item) => ({ id: item.id, version: item.version })),
        };
        code = 'MOVE_CHILDREN';
      } else if (action === 'enable') {
        proposal = { reason, reviewedMembers: values.reviewedMembers };
      }

      const preview = await api<Preview>(`/iam/departments/${department.id}/impact-preview`, {
        method: 'POST',
        body: { action: code, expectedVersion: department.version, proposal },
      });

      const body =
        action === 'end'
          ? {
              reason,
              userExpectedVersion: member!.person.version,
              expectedVersion: department.version,
            }
          : { ...proposal, expectedVersion: department.version };

      const operation =
        action === 'secondary-members'
          ? 'departments.add-member'
          : action === 'end'
            ? 'departments.remove-member'
            : action.endsWith('transfers')
              ? 'departments.transfer-members'
              : `departments.${action}`;
      setReview({
        title: `${titles[action]} · 核对影响`,
        context: targetContext,
        confirmText: `确认${titles[action]}`,
        danger: ['disable', 'archive', 'end'].includes(action),
        preview,
        path: `/iam/departments/${department.id}/${action === 'end' ? `memberships/${member!.relation.id}/end` : action}`,
        method: 'POST',
        operation,
        body,
        done: close,
      });
    } catch (failure) {
      // 业务阻断留在当前动作中回看，能定位的字段使用就近校验。
      setError(applyFormError(form, failure));
    } finally {
      setBusy(false);
    }
  }

  // 迁移显示完整目标与操作原因，实际集合由服务端再次核对。
  return (
    <>
      <Modal
        centered
        open={!review}
        title={titles[action]}
        className="operation-dialog"
        width={560}
        onCancel={requestClose}
        onOk={() => form.submit()}
        okText="核对影响"
        confirmLoading={busy}
        closable={!busy}
        cancelButtonProps={{ disabled: busy }}
        mask={{ closable: false }}
      >
        {(error || choices.error) && (
          <Alert
            type="error"
            title={error ?? choices.error?.message}
            showIcon
            className="form-alert"
          />
        )}
        {targetContext}
        <Form
          name="department-action"
          form={form}
          layout="vertical"
          onFinish={prepare}
          disabled={busy}
          onValuesChange={() => setError(null)}
          scrollToFirstError={{ focus: true }}
        >
          {action === 'secondary-members' && (
            <Form.Item
              name="memberIds"
              label="加入兼任人员"
              rules={[{ required: true, type: 'array', min: 1, message: '请至少选择一名人员' }]}
            >
              <Select
                mode="multiple"
                showSearch={{ searchIcon: selectSearchIcon }}
                filterOption={false}
                onSearch={setSearch}
                onChange={(ids: string[]) =>
                  setSelectedPeople(
                    ids.map((id) =>
                      [...(choices.data ?? []), ...selectedPeople].find(
                        (person) => person.id === id,
                      )!,
                    ),
                  )
                }
                options={[
                  ...(choices.data ?? []),
                  ...selectedPeople.filter(
                    (person) => !choices.data?.some((item) => item.id === person.id),
                  ),
                ].map((person) => ({
                  value: person.id,
                  label: `${person.displayName}（${person.username}）`,
                }))}
              />
            </Form.Item>
          )}
          {action.endsWith('transfers') && (
            <Form.Item
              name="destinationId"
              label="目标部门"
              rules={[{ required: true, message: '请选择原部门子树以外的目标部门' }]}
            >
              <Select
                placeholder="选择目标部门"
                notFoundContent="暂无可用的目标部门"
                showSearch={{ searchIcon: selectSearchIcon }}
                optionFilterProp="label"
                options={destinations.map((item) => ({ value: item.id, label: item.name }))}
              />
            </Form.Item>
          )}
          {member && (
            <Alert
              type="warning"
              title={`将移出 ${member.person.displayName} 在本部门的兼任，其他主兼任和角色保留。`}
              showIcon
              className="form-alert"
            />
          )}
          {action === 'enable' && (
            <Form.Item
              name="reviewedMembers"
              valuePropName="checked"
              rules={[
                {
                  validator: (_, value) =>
                    value ? Promise.resolve() : Promise.reject(new Error('请先完成复核')),
                },
              ]}
            >
              <Checkbox>已复核成员与保留配置，旧来源不自动恢复</Checkbox>
            </Form.Item>
          )}
          <Form.Item
            name="reason"
            label={reasonLabel}
            rules={[
              { required: true, whitespace: true, message: `请填写${reasonLabel}` },
              { max: 500 },
            ]}
          >
            <Input.TextArea
              autoFocus={['disable', 'archive', 'end'].includes(action)}
              autoSize={{ minRows: 3, maxRows: 5 }}
              maxLength={500}
            />
          </Form.Item>
        </Form>
      </Modal>
      {review && <ReviewDialog submission={review} close={() => setReview(null)} />}
    </>
  );
}
