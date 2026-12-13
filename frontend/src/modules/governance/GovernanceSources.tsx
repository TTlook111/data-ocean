import { Checkbox, Descriptions, Drawer, Form, Modal, Select, Space } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { selectSearchIcon } from '../../shared/controlAccessibility';
import { api, queryString } from '../../shared/api';
import { ReadState } from '../../shared/Records';
import { useReturnFocus } from '../../shared/useReturnFocus';
import type { StructureChange } from '../datasource/types';
import type { Page } from '../../shared/contracts';
import type { BusinessNoteExcerpt, Definition, NoteReference } from './types';

/**
 * 保留可回看的固定资料版本或已核实来源。
 */
export type SourcePeek =
  | {
      /** 资料原文与附件的回看入口。 */
      kind: 'note';
      /** 被引用的业务资料编号。 */
      id: string;
      /** 使用的历史资料修订号。 */
      revision: number;
      /** 需要定位的原件编号。 */
      attachmentId?: string | null;
      /** 在资料原文中引用的章节或位置。 */
      section?: string;
    }
  | {
      /** 结构变化的回看入口。 */
      kind: 'change';
      /** 待查看的变化编号。 */
      id: string;
    };

/**
 * 将实际保存的附件位置转成可阅读的行号、页码或单元格。
 */
export function attachmentLocation(section?: string) {
  const [kind, location, cell] = (section ?? '').split(':');
  switch (kind) {
    case 'PDF_PAGE':
      return '第 ' + location + ' 页';
    case 'DOCX_PARAGRAPH':
      return '第 ' + location + ' 段';
    case 'TEXT_LINE':
      return '第 ' + location + ' 行';
    case 'CSV_LINES':
      return '行 ' + location;
    case 'XLSX_CELL':
      return '工作表 ' + location + ' / ' + cell;
    default:
      return undefined;
  }
}

/**
 * 原样展示 B 批的可披露技术值，空值保持明确。
 */
function sourceValue(value: unknown) {
  if (value === null || value === undefined) return '—';
  return typeof value === 'string' ? value : JSON.stringify(value);
}

/**
 * 同一条目内回看确切来源，关闭后把焦点还给原入口。
 */
export function GovernanceSourceDrawer({
  peek,
  source,
  close,
}: {
  /** 当前回看的资料修订或结构变化。 */
  peek: SourcePeek;
  /** 原始证据所属的数据源。 */
  source: string;
  /** 退出证据回看并恢复原操作。 */
  close: () => void;
}) {
  useReturnFocus();
  const note = useQuery({
    queryKey: ['governance-source-note', peek.id, peek.kind === 'note' ? peek.revision : null],
    enabled: peek.kind === 'note',
    queryFn: () =>
      api<BusinessNoteExcerpt>(
        '/business-notes/' +
          peek.id +
          '?' +
          queryString({ revision: peek.kind === 'note' ? peek.revision : null }),
      ),
  });
  const change = useQuery({
    queryKey: ['governance-source-fact', source, peek.id],
    enabled: peek.kind === 'change',
    queryFn: () => api<StructureChange>('/datasources/' + source + '/changes/' + peek.id),
  });
  const query = peek.kind === 'note' ? note : change;

  return (
    <Drawer
      open
      width={640}
      title={peek.kind === 'note' ? '业务说明原文' : '结构变化与核实'}
      onClose={close}
      rootClassName="record-drawer"
    >
      {/* 原件详情继续使用 B 批原文权限。 */}
      <ReadState error={query.error} loading={query.isPending} retry={() => void query.refetch()}>
        {peek.kind === 'note' && note.data && (
          <div className="gov-source-body">
            <h3>{note.data.content.title}</h3>
            <p>第 {note.data.content.revision} 版</p>
            <p className="gov-pre-line">{note.data.content.body}</p>
            {note.data.content.attachments.map((file) => (
              <div key={file.id}>
                <a
                  href={
                    '/api/v1/business-notes/' +
                    peek.id +
                    '/revisions/' +
                    peek.revision +
                    '/files/' +
                    file.id
                  }
                >
                  {file.name}
                </a>
                {file.id === peek.attachmentId && (
                  <span className="table-secondary">
                    {attachmentLocation(peek.section) ?? '引用附件'}
                  </span>
                )}
              </div>
            ))}
          </div>
        )}
        {/* 结构事实直接沿用 B 批已登记的两侧证据。 */}
        {peek.kind === 'change' && change.data && (
          <Descriptions
            column={1}
            items={[
              { key: 'target', label: '来源对象', children: change.data.target },
              { key: 'before', label: '变化前', children: sourceValue(change.data.before) },
              { key: 'after', label: '变化后', children: sourceValue(change.data.after) },
              {
                key: 'review',
                label: '事实核实',
                children: change.data.factState === 'CONFIRMED' ? '已确认' : '待核实',
              },
              ...(change.data.latestReview
                ? [
                    {
                      key: 'evidence',
                      label: '核实依据',
                      children: change.data.latestReview.evidenceText,
                    },
                  ]
                : []),
            ]}
          />
        )}
      </ReadState>
    </Drawer>
  );
}

/**
 * 为当前业务内容选择同一版说明的完整正文和所需附件。
 */
export function GovernanceNotePicker({
  source,
  fields,
  apply,
  close,
}: {
  /** 可供引用的业务资料范围。 */
  source: string;
  /** 可接受资料引用的治理内容项。 */
  fields: {
    /** 资料要绑定的定义字段。 */
    key: keyof Definition;
    /** 引用选择区中的字段名称。 */
    label: string;
  }[];
  /** 将已选资料位置交回当前定义。 */
  apply: (references: NoteReference[], title: string, revision: number) => void;
  /** 放弃选择并返回治理编辑器。 */
  close: () => void;
}) {
  useReturnFocus();
  const [term, setTerm] = useState('');
  const [selected, setSelected] = useState<string>();
  const [selectedContent, setSelectedContent] = useState<string[]>([]);
  const [field, setField] = useState(fields[0]?.key);
  const list = useQuery({
    queryKey: ['governance-note-options', source, term],
    queryFn: () =>
      api<
        Page<{
          /** 可以回看和引用的资料编号。 */
          id: string;
          /** 资料检索结果的标题。 */
          title: string;
        }>
      >(
        '/business-notes?' +
          queryString({ sourceId: source, state: 'ACTIVE', keyword: term, pageSize: 100 }),
      ),
  });
  const detail = useQuery({
    queryKey: ['governance-note-option', selected],
    enabled: Boolean(selected),
    queryFn: () => api<BusinessNoteExcerpt>('/business-notes/' + selected),
  });
  const note = detail.isError ? undefined : detail.data?.content;
  // 正文保留原修订的完整字符范围，每个附件保留自己的原件编号。
  const choices = note
    ? [
        ...(note.body.trim()
          ? [
              {
                value: 'body',
                label: '正文',
                reference: { location: { section: 'BODY', start: 0, end: note.body.length } },
              },
            ]
          : []),
        ...note.attachments.map((file) => ({
          value: file.id,
          label: file.name,
          reference: { attachmentId: file.id, location: { section: 'ATTACHMENT' } },
        })),
      ]
    : [];
  const picked = choices.filter(({ value }) => selectedContent.includes(value));

  /**
   * 一次添加所有勾选项，由工作台统一保存。
   */
  function select() {
    if (!picked.length || !selected || !note || !field) {
      // 未勾选或资料当前不可读时不提交引用。
      return;
    }
    const references = picked.map(({ reference }) => ({
      contentPath: field,
      noteId: selected,
      revisionId: note.revisionId,
      ...reference,
    }));
    apply(references, note.title, note.revision);
  }

  return (
    <Modal
      className="app-dialog"
      open
      centered
      width={680}
      title="引用业务说明"
      okText="添加引用"
      cancelText="取消"
      onCancel={close}
      onOk={select}
      okButtonProps={{ disabled: !picked.length || !field }}
    >
      {/* 选择资料和实际出处分别受 B 批的当前权限和归属保护。 */}
      <Form layout="vertical">
        <Form.Item label="支持的业务内容">
          <Select
            aria-label="支持的业务内容"
            value={field}
            onChange={setField}
            options={fields.map(({ key, label }) => ({ value: key, label }))}
          />
        </Form.Item>
        <Form.Item label="企业业务说明">
          <Select
            aria-label="企业业务说明"
            showSearch={{ searchIcon: selectSearchIcon }}
            filterOption={false}
            value={selected}
            loading={list.isPending}
            onSearch={setTerm}
            onChange={(value) => {
              // 切换资料时清除上一份资料的勾选。
              setSelected(value);
              setSelectedContent([]);
            }}
            options={list.data?.items.map((note) => ({ value: note.id, label: note.title }))}
          />
        </Form.Item>
        {/* 有资料才显示可引用内容，正文和每份附件均可独立勾选。 */}
        {selected && (
          <Form.Item label="引用内容">
            <ReadState
              error={detail.error}
              loading={detail.isPending}
              retry={() => void detail.refetch()}
            >
              {choices.length > 0 ? (
                <Checkbox.Group
                  className="gov-note-choices"
                  aria-label="引用内容"
                  options={choices}
                  value={selectedContent}
                  onChange={setSelectedContent}
                />
              ) : (
                <span className="muted">这份资料没有可引用的正文或附件</span>
              )}
            </ReadState>
          </Form.Item>
        )}
        {list.error && <Space role="alert">{list.error.message}</Space>}
      </Form>
    </Modal>
  );
}
