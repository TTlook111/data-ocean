import { Alert, Button, Form, Input, Select, Space, Tabs, Tag } from 'antd';
import { ArrowRightOutlined, PlusOutlined } from '@ant-design/icons';
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { Link, useLocation, useNavigate, useParams } from 'react-router';
import { workspaceParent } from '../../app/workspaceParent';
import { selectSearchIcon, useAppFeedback } from '../../shared/controlAccessibility';
import { api, mutation, queryString } from '../../shared/api';
import { RecordTable } from '../../shared/RecordTable';
import { ReadState, displayTime, readErrorMessage } from '../../shared/Records';
import { allowed, useSession } from '../../shared/session';
import { SourceUnavailable, useSourceSelection } from '../datasource/CollectionPage';
import type { Page } from '../../shared/contracts';
import {
  documentStates,
  factKindNames,
  type DocumentTestReturn,
  type FactOption,
  type KnowledgeDocument,
  type KnowledgeFact,
  type KnowledgeRow,
} from './types';
import { useKnowledgeDraft } from './useKnowledgeDraft';
import './knowledge.css';

/** 表单保存实际正文，依据按确切修订选择。 */
type Draft = {
  /** 业务事项名。 */
  title: string;
  /** 用户拟支持的业务用途。 */
  purpose: string;
  /** 已确认的排除和限制。 */
  exclusions: string;
  /** 每行一个代表性问题。 */
  questions: string;
  /** 本修订明确引用的其他正式文档身份。 */
  requiredDocuments: string[];
  /** 正文内各节与实际证据。 */
  sections: {
    /** 编辑中的章节标题。 */
    title: string;
    /** 章节正文草稿。 */
    body: string;
    /** 与正式依据分离的原稿和维护备注。 */
    editorNote?: string;
    /** 与本节关联的已选治理依据。 */
    referenceKeys: string[];
  }[];
};

/**
 * 阅读与编辑使用同一章节顺序。序号独占一列，换行从标题起点继续。
 */
function ChapterLabel({
  index,
  title,
}: {
  /** 文档中的实际位置，增删章节后随列表更新。 */
  index: number;
  /** 保留原始标题，不拆分业务名称或重新生成目录。 */
  title: string;
}) {
  return (
    <>
      {/* 辅助技术通过有序列表识别顺序，按钮名称沿用完整标题。 */}
      <span className="knowledge-chapter-number" aria-hidden>
        {String(index + 1).padStart(2, '0')}
      </span>
      <span className="knowledge-chapter-title">{title}</span>
    </>
  );
}

/**
 * 加载当前可读文档或准备独立的新草稿。
 */
export function KnowledgeDocumentPage() {
  const { id } = useParams();
  const { params, setParams, sources, selected, unavailable } = useSourceSelection(
    'KNOWLEDGE',
    'detail',
  );
  const navigate = useNavigate();
  const location = useLocation();
  // 新增和已有文档都只接受当前可选范围内的确切来源。
  const source = selected?.id;
  const sourceName = selected?.name;
  const revisionId = params.get('revisionId');
  const tab = params.get('tab') ?? 'body';
  const path = '/knowledge/sources/' + source + '/documents';
  const existing = id !== 'new';
  const document = useQuery({
    queryKey: ['knowledge-document', source, id, revisionId],
    enabled: Boolean(source && id && existing),
    // 编辑期间不因切回窗口或网络恢复覆盖用户打开的修订，提交仍核验版本。
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: () => api<KnowledgeDocument>(path + '/' + id + '?' + queryString({ revisionId })),
  });
  const navigation = location.state as {
    /** 返回文档列表时还原的筛选和页码。 */
    listSearch?: string;
    /** 仅对用户从列表或生成结果打开的原版本进入编辑。 */
    editVersion?: number;
  } | null;
  const listSearch = navigation?.listSearch ?? '?' + queryString({ source });

  if (!params.has('source')) {
    // 缺少来源的独立地址不创建草稿。
    return (
      <Alert
        title="请从知识文档列表选择数据源"
        type="warning"
        action={<Button onClick={() => navigate('/knowledge')}>返回列表</Button>}
      />
    );
  }

  if (!source) {
    // 失效时不能把原文档或草稿带到其他源，重选只进入文档列表。
    return (
      <ReadState
        loading={sources.isPending}
        error={sources.error}
        retry={() => void sources.refetch()}
      >
        <SourceUnavailable
          {...unavailable}
          choose={(next) => navigate('/knowledge?' + queryString({ source: next }))}
        />
      </ReadState>
    );
  }
  if (!existing) {
    // 新建表单也按来源隔离，避免跨源保留输入或提交编号。
    return (
      <DocumentEditor
        key={source}
        source={source}
        sourceName={sourceName}
        listSearch={listSearch}
      />
    );
  }
  return (
    <ReadState
      loading={document.isPending}
      error={document.error}
      retry={() => void document.refetch()}
    >
      {document.data && (
        <DocumentEditor
          key={document.data.revisionId}
          source={source}
          sourceName={sourceName}
          current={document.data}
          listSearch={listSearch}
          startEditing={navigation?.editVersion === document.data.document.version && !revisionId}
          tab={tab}
          switchTab={(tab) =>
            setParams(queryString({ source, revisionId, tab }), {
              replace: true,
              state: { ...(location.state as object | null), editVersion: undefined },
            })
          }
          showRevision={(revision) =>
            setParams(queryString({ source, revisionId: revision }), {
              state: { ...(location.state as object | null), editVersion: undefined },
            })
          }
        />
      )}
    </ReadState>
  );
}

/**
 * 草稿编辑和历史查看沿用同一文档上下文。
 */
function DocumentEditor({
  source,
  sourceName,
  current,
  listSearch,
  startEditing = false,
  tab = 'body',
  switchTab,
  showRevision,
}: {
  /** 当前文档归属的来源。 */
  source: string;
  /** 正文编辑区显示的来源名称。 */
  sourceName?: string;
  /** 正在编辑的实际修订，创建时为空。 */
  current?: KnowledgeDocument;
  /** 原文档列表的查询条件。 */
  listSearch: string;
  /** 允许列表的有权编辑入口直达当前文档草稿。 */
  startEditing?: boolean;
  /** 当前展示的文档工作区。 */
  tab?: string;
  /** 切换正文、依据或历史视图。 */
  switchTab?: (tab: string) => void;
  /** 回看指定的不可变修订。 */
  showRevision?: (revision?: string) => void;
}) {
  const session = useSession();
  const location = useLocation();
  const cache = useQueryClient();
  const navigate = useNavigate();
  const { message, modal } = useAppFeedback();
  const [form] = Form.useForm<Draft>();
  const [editing, setEditing] = useState(
    !current || (startEditing && allowed(session, 'knowledge.edit')),
  );
  const [chapter, setChapter] = useState(0);
  const [draftPane, setDraftPane] = useState<'info' | 'documents' | number>('info');
  const draftSections = Form.useWatch('sections', { form, preserve: true }) as
    Draft['sections'] | undefined;
  const [basisSection, setBasisSection] = useState<number>();
  const draft = useKnowledgeDraft();
  const heading = useRef<HTMLHeadingElement>(null);
  const commandRef = useRef<{
    /** 判断编辑内容是否仍与上次提交一致的快照。 */
    payload: string;
    /** 相同内容重试时沿用的命令编号。 */
    command: string;
  }>(undefined);
  const [error, setError] = useState<Error>();
  // 搜索结果按来源和关键词分页；编辑期间另存实际选择，避免换页后丢失修订。
  const [factKeyword, setFactKeyword] = useState('');
  const [pickedFacts, setPickedFacts] = useState(new Map<string, KnowledgeFact>());
  const [dependencyKeyword, setDependencyKeyword] = useState('');
  const historic = Boolean(current && current.document.headRevisionId !== current.revisionId);
  // 只从已读回的历史正文记录返回位置，题单接口仍按文档查询。
  const documentTestReturn: DocumentTestReturn | undefined =
    current && historic
      ? {
          source,
          documentId: current.document.id,
          revisionId: current.revisionId,
          number: current.history.find((revision) => revision.id === current.revisionId)?.number,
          state: location.state,
        }
      : undefined;
  const chosen = current?.references.filter((ref) => ref.selected) ?? [];
  const approve = current?.document.state === 'DRAFT' && allowed(session, 'knowledge.confirm');
  const missing = approve ? confirmationNeeds(current) : [];
  const chapterIndex = Math.min(chapter, Math.max(0, (current?.content.sections.length ?? 1) - 1));
  const section = current?.content.sections[chapterIndex];
  const sectionReferences =
    current?.references.filter((ref) => ref.sectionIndex === chapterIndex) ?? [];
  // 依据数量按当前章节的真实条目统计，详细内容仍沿用依据页签。
  const referenceCounts = new Map<string, number>();
  for (const ref of sectionReferences) {
    const kind = ref.target.kind;
    referenceCounts.set(kind, (referenceCounts.get(kind) ?? 0) + 1);
  }
  const options = useInfiniteQuery({
    queryKey: ['knowledge-facts', source, factKeyword],
    enabled: editing && allowed(session, 'knowledge.edit'),
    initialPageParam: 1,
    queryFn: ({ pageParam, signal }) =>
      api<Page<FactOption>>(
        '/knowledge/sources/' +
          source +
          '/facts?' +
          queryString({ keyword: factKeyword, pageNum: pageParam, pageSize: 30 }),
        { signal },
      ),
    getNextPageParam: (last) =>
      last.pageNum * last.pageSize < last.total ? last.pageNum + 1 : undefined,
  });
  // 已保存引用和本轮新增项仅用于回显与提交，不能冒充本次可选搜索结果。
  const choices = new Map(pickedFacts);
  chosen.forEach((ref) => {
    const fact = { target: ref.target, revisionId: ref.factRevisionId, label: ref.label };
    choices.set(factKey(fact), fact);
  });
  const matches = new Map<string, KnowledgeFact>();
  for (const page of options.data?.pages ?? []) {
    // 后端核实当前来源可见性及完整分页，失效目标不提供新增入口。
    for (const { fact } of page.items) {
      if (fact) {
        // 只保留选择器所需的身份和显示名，不复制治理正文。
        const { target, revisionId, label } = fact;
        matches.set(factKey(fact), { target, revisionId, label });
      }
    }
  }
  const documentOptions = useInfiniteQuery({
    queryKey: ['knowledge-document-dependencies', source, dependencyKeyword],
    enabled: editing && allowed(session, 'knowledge.edit'),
    initialPageParam: 1,
    queryFn: ({ pageParam }) =>
      api<Page<KnowledgeRow>>(
        '/knowledge/sources/' +
          source +
          '/documents?' +
          queryString({ keyword: dependencyKeyword, pageNum: pageParam, pageSize: 30 }),
      ),
    getNextPageParam: (page) =>
      page.pageNum * page.pageSize < page.total ? page.pageNum + 1 : undefined,
  });
  // 已保存的引用在搜索和分页后继续显示名称。
  const documents = new Map((current?.requiredDocuments ?? []).map(({ id, title }) => [id, title]));
  documentOptions.data?.pages.forEach(({ items }) =>
    items.forEach(({ id, title }) => {
      if (id !== current?.document.id) documents.set(id, title);
    }),
  );
  const initial: Draft = {
    title: current?.content.title ?? '',
    purpose: current?.content.purpose ?? '',
    exclusions: current?.content.exclusions ?? '',
    questions: current?.content.questions.join('\n') ?? '',
    requiredDocuments: current?.requiredDocuments?.map(({ id }) => id) ?? [],
    sections: current?.content.sections.map((section, index) => ({
      ...section,
      referenceKeys: chosen
        .filter((ref) => ref.sectionIndex === index)
        .map((ref) =>
          factKey({ target: ref.target, revisionId: ref.factRevisionId, label: ref.label }),
        ),
    })) ?? [{ title: '用途与口径', body: '', referenceKeys: [] }],
  };
  const path =
    '/knowledge/sources/' + source + '/documents' + (current ? '/' + current.document.id : '');
  /**
   * 预览和保存必须使用同一组真实治理修订，不能用不可见目标补数。
   */
  function sectionInput({ title, body, editorNote, referenceKeys }: Draft['sections'][number]) {
    return {
      title,
      body,
      editorNote,
      facts: (referenceKeys ?? []).map((key) => {
        // 已选修订失效时提示重新核对，禁止自动换成最新修订。
        const fact = choices.get(key);
        if (!fact) throw new Error('请重新核对章节依据');
        return { ...fact.target, revisionId: fact.revisionId };
      }),
    };
  }

  const previewRequest = useRef<AbortController | null>(null);
  useEffect(() => {
    // 离开本节、取消编辑或卸载页面后，旧回执不得再弹窗或写入新草稿。
    return () => previewRequest.current?.abort();
  }, [draftPane, editing]);

  const preview = useMutation({
    mutationFn: async (index: number) => {
      // 请求期间即使编辑内容变化也不覆盖新稿。
      const before = form.getFieldValue(['sections', index]) as Draft['sections'][number];
      const snapshot = JSON.stringify(before);
      const request = new AbortController();
      previewRequest.current = request;
      const result = await api<{ title: string; body: string }>(
        '/knowledge/sources/' + source + '/documents/section-preview',
        {
          method: 'POST',
          signal: request.signal,
          body: {
            ...sectionInput(before),
            title: before.title?.trim() || '未命名章节',
            editorNote: undefined,
          },
        },
      );
      return { index, before, snapshot, result, signal: request.signal };
    },
    onSuccess: async ({ index, before, snapshot, result, signal }) => {
      // 网络响应可能先于取消送达。弹窗前和用户采纳时均复核当前编辑状态。
      const valid = () =>
        !signal.aborted && JSON.stringify(form.getFieldValue(['sections', index])) === snapshot;
      if (!valid()) return;
      if (before.title === result.title && before.body === result.body) {
        void message.success('本节与治理依据一致');
        return;
      }
      const note = [
        before.editorNote,
        before.body?.trim() ? [before.title, before.body].join('\n') : undefined,
      ]
        .filter(Boolean)
        .join('\n\n');
      if (note.length > 24000) {
        void message.warning('原稿和备注过长，请先整理本节的编辑备注');
        return;
      }
      const accepted = await modal.confirm({
        title: '核对本节治理正文',
        width: 800,
        content: (
          <div className="knowledge-projection">
            {/* 只替换明确核对的一节，原说明保留在编辑备注中。 */}
            <div className="knowledge-generation-comparison">
              <div>
                <strong>当前稿</strong>
                <p>{before.title}</p>
                <p>{before.body}</p>
              </div>
              <div>
                <strong>治理依据</strong>
                <p>{result.title}</p>
                <p>{result.body}</p>
              </div>
            </div>
            <p>原稿保留在编辑备注中。新增业务口径须先回治理确认。</p>
          </div>
        ),
        okText: '采用治理正文',
        cancelText: '保留当前稿',
        focusable: { autoFocusButton: 'cancel' },
      });
      if (accepted && valid()) {
        // 程序化填表不会触发输入回调，需主动启用未保存保护。
        form.setFieldValue(['sections', index], {
          ...before,
          title: result.title,
          body: result.body,
          editorNote: note,
        });
        draft.change(true);
        setError(undefined);
      }
    },
    onError: (failure) => {
      // 离开编辑区时主动中断不属于连接故障。
      if (!previewRequest.current?.signal.aborted) setError(failure);
    },
  });
  const save = useMutation({
    onMutate: () => {
      // 保存的是用户当前确认的草稿，不能被稍后返回的核对回执改写。
      previewRequest.current?.abort();
      draft.startWrite();
    },
    mutationFn: async ({
      action,
      values,
    }: {
      /** 选定的文档办理动作。 */
      action: 'save' | 'confirm';
      /** 当前表单待保存的修订内容。 */
      values?: Draft;
    }) => {
      const body =
        action === 'confirm'
          ? {
              revisionId: current?.revisionId,
              expectedVersion: current?.document.version,
            }
          : {
              ...values,
              questions: (values?.questions ?? '')
                .split('\n')
                .map((line) => line.trim())
                .filter(Boolean),
              sections: values?.sections.map(sectionInput),
              expectedVersion: current?.document.version,
            };
      const payload = JSON.stringify({ action, body });
      if (commandRef.current?.payload !== payload) {
        // 相同输入的网络重试保持原命令。
        commandRef.current = { payload, command: crypto.randomUUID() };
      }
      return mutation(
        action === 'confirm' ? path + '/confirmations' : current ? path + '/draft' : path,
        current && action === 'save' ? 'PUT' : 'POST',
        body,
        action === 'confirm' ? 'knowledge.confirm' : 'knowledge.edit',
        commandRef.current.command,
      );
    },
    onSuccess: async (result, { action }) => {
      // 已落库才清理离开保护并刷新阅读视图。
      draft.finishWrite(true);
      setError(undefined);
      // 消耗列表的直达编辑状态，刷新新修订后回到阅读视图。
      if (startEditing) switchTab?.(tab);
      await Promise.all([
        cache.invalidateQueries({ queryKey: ['knowledge-documents', source] }),
        cache.invalidateQueries({ queryKey: ['knowledge-document-dependencies', source] }),
        cache.invalidateQueries({ queryKey: ['knowledge-document', source, result.targetId] }),
      ]);
      setEditing(false);
      if (!current)
        navigate('/knowledge/' + result.targetId + '?' + queryString({ source }), {
          replace: true,
          state: { listSearch },
        });
      void message.success(action === 'confirm' ? '文档已确认' : '草稿已保存');
    },
    onError: (failure) => {
      draft.finishWrite(false);
      setError(failure);
    },
  });

  useEffect(() => {
    // 详情进入后直接从文档标题开始阅读。
    heading.current?.focus();
  }, []);

  /**
   * 等待本次确认回执。失败原因由详情页展示，关闭遮罩后才能继续核对原稿。
   */
  function confirmRevision() {
    let rejected = false;
    void modal.confirm({
      title: '确认当前修订？',
      content: '请核对各节正文和治理依据。',
      okText: '确认当前修订',
      cancelText: '继续核对',
      focusable: { autoFocusButton: 'cancel' },
      onOk: async () => {
        try {
          // 提交期间保留弹窗的等待状态，避免反复确认同一修订。
          await save.mutateAsync({ action: 'confirm' });
        } catch {
          // onError 已保留原稿和具体错误，继续向弹窗抛出会把操作入口挡在遮罩后。
          rejected = true;
        }
      },
      afterClose: () => {
        // 只在原详情仍挂载时引导编辑；没有编辑权或取消时沿用弹窗的默认焦点恢复。
        if (rejected && heading.current?.isConnected) {
          document.getElementById('knowledge-edit-document')?.focus();
        }
      },
    });
  }

  /**
   * 返回原列表时让查询与入口按钮一并恢复。
   */
  function back() {
    const parent = workspaceParent('/knowledge/:id', location, session.permissionCodes);
    if (parent?.label === '知识概览') {
      // 从期末对账打开的原修订返回原统计期间。
      navigate(parent.url);
      return;
    }
    navigate('/knowledge' + listSearch, {
      state: { focusDocument: current?.document.id ?? 'new' },
    });
  }

  /**
   * 取消当前草稿，保留原正文和页签。
   */
  function cancel() {
    if (!current) {
      back();
      return;
    }
    void draft.cancel(() => {
      form.resetFields();
      setDraftPane('info');
      setEditing(false);
      setError(undefined);
      // 取消直达编辑后，同一文档的历史切换不再自动打开表单。
      if (startEditing) switchTab?.(tab);
      requestAnimationFrame(() => document.getElementById('knowledge-edit-document')?.focus());
    });
  }

  /**
   * 焦点定位到新添加的章节名称。
   */
  function addSection(add: (value: Draft['sections'][number]) => void, index: number) {
    add({ title: '', body: '', referenceKeys: [] });
    setDraftPane(index);
    requestAnimationFrame(() => form.scrollToField(['sections', index, 'title'], { focus: true }));
  }

  /**
   * 依据链接回到 C 批同源、同类型的治理条目。
   */
  function openFact(ref: KnowledgeDocument['references'][number]) {
    const { objectId, kind, targetId } = ref.target;
    const discovery = kind === 'RELATION' || kind === 'METRIC';
    navigate(
      '/governance/' +
        objectId +
        '?' +
        queryString({
          source,
          entry: kind === 'COLUMN' ? targetId : 'table',
          section: kind === 'RELATION' ? 'relations' : kind === 'METRIC' ? 'metrics' : undefined,
          candidate: discovery ? targetId : undefined,
        }),
    );
  }

  return (
    <section
      className="panel knowledge-document knowledge-document-detail"
      aria-label="知识文档详情"
    >
      <header className="knowledge-heading">
        <div className="knowledge-heading-main">
          <div className="knowledge-title">
            <h1 ref={heading} tabIndex={-1}>
              {current?.content.title ?? '新增文档'}
            </h1>
            {sourceName && <small className="knowledge-source-name">{sourceName}</small>}
          </div>
          {current && (
            <Tag
              color={!historic && current.document.state === 'CONFIRMED' ? 'success' : undefined}
            >
              {historic ? '历史修订' : documentStates[current.document.state]}
              {documentTestReturn?.number && ` · 第 ${documentTestReturn.number} 版`}
            </Tag>
          )}
        </div>
        {historic && <Button onClick={() => showRevision?.()}>返回当前修订</Button>}
      </header>
      {editing && allowed(session, 'knowledge.edit') ? (
        <Form
          form={form}
          layout="vertical"
          initialValues={initial}
          disabled={save.isPending}
          onValuesChange={(_, values) => {
            // 恢复原内容后不再提示放弃修改。
            draft.change(draftKey(values) !== draftKey(initial));
            setError(undefined);
          }}
          onFinish={(values) => save.mutate({ action: 'save', values })}
          className="knowledge-edit knowledge-draft-form"
          onFinishFailed={({ errorFields }) => {
            // 必填字段可能在其他分区，先打开该分区再聚焦输入。
            const name = errorFields[0]?.name;
            if (!name) return;
            setDraftPane(
              name[0] === 'sections' && typeof name[1] === 'number'
                ? name[1]
                : name[0] === 'requiredDocuments'
                  ? 'documents'
                  : 'info',
            );
            requestAnimationFrame(() => form.scrollToField(name, { focus: true }));
          }}
        >
          <div className="knowledge-draft-workspace">
            <Form.List name="sections">
              {(fields, { add, remove }) => (
                <>
                  {/* 沿实际文档结构切换，每节字段仍注册在同一份表单。 */}
                  <nav className="knowledge-draft-nav" aria-label="文档编辑分区">
                    <Button
                      type="text"
                      aria-current={draftPane === 'info' ? 'page' : undefined}
                      onClick={() => setDraftPane('info')}
                    >
                      文档职责
                    </Button>
                    <Button
                      type="text"
                      aria-current={draftPane === 'documents' ? 'page' : undefined}
                      onClick={() => setDraftPane('documents')}
                    >
                      引用文档
                    </Button>
                    <div className="knowledge-draft-chapters">
                      {/* 添加动作归入章节组标题，列表只承载可切换的章节。 */}
                      <div className="knowledge-draft-chapter-header">
                        <strong>章节</strong>
                        <Button
                          type="text"
                          size="small"
                          icon={<PlusOutlined aria-hidden />}
                          disabled={fields.length >= 12}
                          onClick={() => addSection(add, fields.length)}
                        >
                          添加章节
                        </Button>
                      </div>
                      <ol className="knowledge-chapter-list">
                        {fields.map(({ key, name }) => {
                          // 新增或清空标题时，用章节位置定位当前录入项。
                          const title =
                            (
                              draftSections?.[name]?.title ?? initial.sections[name]?.title
                            )?.trim() || '第 ' + (name + 1) + ' 节';
                          return (
                            <li key={key}>
                              <Button
                                className="knowledge-chapter-link"
                                type="text"
                                title={title}
                                aria-current={draftPane === name ? 'page' : undefined}
                                onClick={() => setDraftPane(name)}
                              >
                                <ChapterLabel index={name} title={title} />
                              </Button>
                            </li>
                          );
                        })}
                      </ol>
                    </div>
                  </nav>
                  {fields.map(({ key, name }) => (
                    <section
                      className="knowledge-section knowledge-draft-pane"
                      hidden={draftPane !== name}
                      key={key}
                      aria-label={'第 ' + (name + 1) + ' 节'}
                    >
                      <Form.Item
                        name={[name, 'title']}
                        label="章节名称"
                        rules={[{ required: true, whitespace: true, message: '请填写章节名称' }]}
                      >
                        <Input maxLength={100} />
                      </Form.Item>
                      <Form.Item name={[name, 'body']} label="章节正文">
                        <Input.TextArea rows={5} maxLength={6000} />
                      </Form.Item>
                      {/* 仅把本节事实送审，编辑原稿不会作为新的正式依据。 */}
                      <Button
                        type="link"
                        // 当前按钮用加载态防止重复核对，保留焦点供对照弹窗关闭后返回。
                        loading={preview.isPending && preview.variables === name}
                        aria-busy={preview.isPending && preview.variables === name}
                        disabled={
                          save.isPending ||
                          (preview.isPending && preview.variables !== name) ||
                          !draftSections?.[name]?.referenceKeys?.length
                        }
                        onClick={() => {
                          if (!preview.isPending) preview.mutate(name);
                        }}
                      >
                        核对治理正文
                      </Button>
                      <Form.Item name={[name, 'editorNote']} label="编辑备注（不参与问数）">
                        <Input.TextArea autoSize={{ minRows: 1, maxRows: 6 }} maxLength={24000} />
                      </Form.Item>
                      <Form.Item name={[name, 'referenceKeys']} label="已确认治理依据">
                        <Select
                          mode="multiple"
                          showSearch={{
                            searchIcon: selectSearchIcon,
                            filterOption: false,
                            onSearch: setFactKeyword,
                          }}
                          maxCount={24}
                          placeholder="从当前来源选择已确认的治理定义"
                          loading={options.isFetching}
                          notFoundContent={options.isFetching ? '正在查找' : '暂无匹配依据'}
                          options={[...matches].map(([value, fact]) => ({
                            value,
                            label: factLabel(fact),
                          }))}
                          labelRender={({ value, label }) => {
                            // 当前结果未含选中项时仍显示原修订名。
                            const fact = choices.get(String(value));
                            return fact ? factLabel(fact) : label;
                          }}
                          onSelect={(key: string) => {
                            // 用户选中时固定该修订，禁止清空搜索后自动替换为另一版本。
                            const selected = matches.get(key);
                            if (selected) {
                              setPickedFacts((previous) => new Map(previous).set(key, selected));
                            }
                            setFactKeyword('');
                          }}
                          onOpenChange={(open) => {
                            // 同一表单中的其他章节不继承上次查找条件。
                            if (!open) setFactKeyword('');
                          }}
                          onPopupScroll={(event) => {
                            // 保留已选内容，滚动到底继续读取同源依据。
                            const node = event.currentTarget;
                            if (
                              options.hasNextPage &&
                              !options.isFetchingNextPage &&
                              node.scrollTop + node.clientHeight >= node.scrollHeight - 12
                            )
                              void options.fetchNextPage();
                          }}
                        />
                      </Form.Item>
                      {fields.length > 1 && (
                        <Button
                          type="link"
                          danger
                          aria-label={'移除第 ' + (name + 1) + ' 节'}
                          onClick={() => {
                            const section = form.getFieldValue([
                              'sections',
                              name,
                            ]) as Draft['sections'][number];
                            // 已填写的章节先明确用户的移除决定。
                            if (
                              section.title ||
                              section.body ||
                              section.editorNote ||
                              section.referenceKeys?.length
                            ) {
                              void modal.confirm({
                                title: '移除本节？',
                                content: section.title || '本节已有内容，移除后不会随草稿保存。',
                                okText: '移除',
                                cancelText: '保留',
                                okButtonProps: { danger: true },
                                focusable: { autoFocusButton: 'cancel' },
                                onOk: () => {
                                  remove(name);
                                  setDraftPane(Math.max(0, name - 1));
                                },
                              });
                            } else {
                              remove(name);
                              setDraftPane(Math.max(0, name - 1));
                            }
                          }}
                        >
                          移除本节
                        </Button>
                      )}
                    </section>
                  ))}
                </>
              )}
            </Form.List>
            <section
              className="knowledge-draft-pane"
              hidden={draftPane !== 'info'}
              aria-label="文档职责"
            >
              {/* 编辑区保留用途、实际边界、代表性问题及各节证据。 */}
              <Form.Item
                name="title"
                label="文档名称"
                rules={[{ required: true, whitespace: true, message: '请填写文档名称' }]}
              >
                <Input maxLength={120} />
              </Form.Item>
              <Form.Item name="purpose" label="用途">
                <Input.TextArea rows={2} maxLength={1000} />
              </Form.Item>
              <Form.Item name="exclusions" label="适用边界">
                <Input.TextArea rows={2} maxLength={1000} />
              </Form.Item>
              <Form.Item name="questions" label="代表性问题">
                <Input.TextArea rows={2} placeholder="每行填写一个问题" />
              </Form.Item>
            </section>
            <section
              className="knowledge-draft-pane"
              hidden={draftPane !== 'documents'}
              aria-label="引用文档"
            >
              {/* 文档间的必要引用与每节的治理事实分开录入。 */}
              <Form.Item name="requiredDocuments" label="必要引用文档">
                <Select
                  mode="multiple"
                  showSearch={{ searchIcon: selectSearchIcon }}
                  filterOption={false}
                  maxCount={24}
                  placeholder="选择必要引用的同源文档"
                  onSearch={setDependencyKeyword}
                  options={[...documents].map(([id, title]) => ({ value: id, label: title }))}
                  loading={documentOptions.isFetching}
                  onPopupScroll={(event) => {
                    // 长列表滚到底再读取后续当前源文档。
                    const node = event.currentTarget;
                    if (
                      documentOptions.hasNextPage &&
                      !documentOptions.isFetchingNextPage &&
                      node.scrollTop + node.clientHeight >= node.scrollHeight - 12
                    ) {
                      void documentOptions.fetchNextPage();
                    }
                  }}
                />
              </Form.Item>
              {documentOptions.error && (
                <Alert
                  type="warning"
                  title={readErrorMessage(documentOptions.error)}
                  action={<Button onClick={() => void documentOptions.refetch()}>重试</Button>}
                />
              )}
            </section>
          </div>
          {options.error && <Alert type="error" title={readErrorMessage(options.error)} />}
          {error && <Alert type="error" title={readErrorMessage(error)} />}
          <footer className="knowledge-actions">
            {draft.changed && <span className="knowledge-action-note">有未保存的修改</span>}
            <Space>
              <Button onClick={cancel}>取消</Button>
              <Button
                type="primary"
                htmlType="submit"
                disabled={!draft.changed}
                loading={save.isPending}
              >
                保存草稿
              </Button>
            </Space>
          </footer>
        </Form>
      ) : current ? (
        <>
          <Tabs
            activeKey={tab}
            onChange={(next) => {
              // 直接打开依据页签时包含全部章节。
              setBasisSection(undefined);
              switchTab?.(next);
            }}
            tabBarExtraContent={
              tab === 'body' &&
              allowed(session, 'test-cases.view') && (
                <Link
                  className="knowledge-related-tests"
                  to={'/test-cases?' + queryString({ source, documentId: current.document.id })}
                  state={documentTestReturn ? { documentTestReturn } : undefined}
                >
                  相关标准题 <ArrowRightOutlined aria-hidden="true" />
                </Link>
              )
            }
            items={[
              { key: 'body', label: '正文' },
              { key: 'facts', label: '范围与依据' },
              { key: 'history', label: '修订与发布' },
            ]}
          />
          <article
            className={
              tab === 'body'
                ? 'knowledge-content knowledge-body-read'
                : 'knowledge-content knowledge-detail-tab'
            }
          >
            {tab === 'body' && section && (
              <div className="knowledge-reader">
                {/* 多章节才显示目录，序号与正文和校验消息的章节位置一致。 */}
                {current.content.sections.length > 1 && (
                  <nav aria-label="文档章节">
                    <div className="knowledge-chapter-heading">
                      <strong>章节目录</strong>
                      <span>
                        {chapterIndex + 1} / {current.content.sections.length}
                      </span>
                    </div>
                    <ol className="knowledge-chapter-list">
                      {current.content.sections.map((item, index) => (
                        <li key={index}>
                          <Button
                            type="text"
                            className="knowledge-chapter-link"
                            title={item.title}
                            aria-current={chapterIndex === index ? 'true' : undefined}
                            onClick={() => setChapter(index)}
                          >
                            <ChapterLabel index={index} title={item.title} />
                          </Button>
                        </li>
                      ))}
                    </ol>
                  </nav>
                )}
                <div className="knowledge-reading-pane">
                  <div className="knowledge-reading-layout">
                    <section
                      className="knowledge-section knowledge-reading-section"
                      aria-label={section.title}
                    >
                      <h2>{section.title}</h2>
                      <p>{section.body || '本节暂无正文'}</p>
                      {section.editorNote && (
                        <details>
                          <summary>编辑备注（不参与问数）</summary>
                          <p>{section.editorNote}</p>
                        </details>
                      )}
                    </section>
                    {/* 正文旁只展示本节实际引用，保留原有下钻范围。 */}
                    {sectionReferences.length > 0 && (
                      <aside className="knowledge-reading-basis" aria-label="本节治理依据">
                        <h3>本节治理依据</h3>
                        <dl>
                          {[...referenceCounts].map(([kind, count]) => (
                            <div key={kind}>
                              <dt>{factKindNames[kind] ?? kind}</dt>
                              <dd>{count} 项</dd>
                            </div>
                          ))}
                        </dl>
                        <Button
                          type="link"
                          className="knowledge-basis-link"
                          aria-label={
                            '查看本节关联的治理依据（' + sectionReferences.length + ' 项）'
                          }
                          onClick={() => {
                            // 从正文跳转时先展示当前章节的引用。
                            setBasisSection(chapterIndex);
                            switchTab?.('facts');
                          }}
                        >
                          查看 {sectionReferences.length} 项依据{' '}
                          <ArrowRightOutlined aria-hidden="true" />
                        </Button>
                      </aside>
                    )}
                  </div>
                </div>
              </div>
            )}
            {tab === 'facts' && (
              <>
                <dl className="knowledge-facts-summary">
                  <div>
                    <dt>用途</dt>
                    <dd>{current.content.purpose || '—'}</dd>
                  </div>
                  <div>
                    <dt>适用边界</dt>
                    <dd>{current.content.exclusions || '—'}</dd>
                  </div>
                  <div>
                    <dt>代表性问题</dt>
                    <dd>{current.content.questions.join('、') || '—'}</dd>
                  </div>
                </dl>
                {Boolean(current.requiredDocuments?.length) && (
                  <section aria-label="必要引用文档">
                    <h2>必要引用文档</h2>
                    <ul>
                      {current.requiredDocuments.map((link) => (
                        <li key={link.id}>{link.title}</li>
                      ))}
                    </ul>
                  </section>
                )}
                <section aria-label="治理依据">
                  <div className="knowledge-basis-heading">
                    <h2>
                      {basisSection === undefined
                        ? '治理依据'
                        : (current.content.sections[basisSection]?.title ?? '本节') + ' · 治理依据'}
                    </h2>
                    {basisSection !== undefined && (
                      <Button type="link" onClick={() => setBasisSection(undefined)}>
                        查看全部依据
                      </Button>
                    )}
                  </div>
                  {/* 四列沿整块工作区展开，长修订编号保留原值。 */}
                  <RecordTable<KnowledgeDocument['references'][number]>
                    className="knowledge-detail-table"
                    rowKey={(ref) =>
                      [ref.sectionIndex, ref.target.kind, ref.target.targetId].join(':')
                    }
                    dataSource={current.references.filter(
                      (ref) => basisSection === undefined || ref.sectionIndex === basisSection,
                    )}
                    pagination={false}
                    flexibleColumns={[0, 1, 2]}
                    scroll={{ x: 620 }}
                    emptyDescription="暂无治理依据"
                    columns={[
                      {
                        title: '依据',
                        width: 220,
                        render: (_, ref) => (
                          <div className="knowledge-reference-title">
                            <span className="cell-text" title={ref.label}>
                              {ref.label}
                            </span>
                            <small className="table-secondary">
                              {current.content.sections[ref.sectionIndex]?.title}
                            </small>
                          </div>
                        ),
                      },
                      {
                        title: '引用关系',
                        width: 118,
                        render: (_, ref) => <Tag>{ref.selected ? '主动引用' : '必要依赖'}</Tag>,
                      },
                      { title: '修订', dataIndex: 'factRevisionId', width: 156, ellipsis: true },
                      ...(allowed(session, 'governance.view')
                        ? [
                            {
                              title: '操作',
                              width: 112,
                              className: 'knowledge-table-action',
                              render: (
                                _: unknown,
                                ref: KnowledgeDocument['references'][number],
                              ) => (
                                <Button
                                  type="link"
                                  aria-label={'查看治理：' + ref.label}
                                  onClick={() => openFact(ref)}
                                >
                                  查看治理
                                </Button>
                              ),
                            },
                          ]
                        : []),
                    ]}
                  />
                </section>
              </>
            )}
            {tab === 'history' && (
              <RecordTable<KnowledgeDocument['history'][number]>
                className="knowledge-detail-table knowledge-revision-table"
                rowKey="id"
                dataSource={current.history}
                pagination={false}
                flexibleColumns={[0, 1, 2]}
                emptyDescription="暂无修订"
                scroll={{ x: 520 }}
                columns={[
                  {
                    title: '版本',
                    width: 144,
                    render: (_, revision) => `第 ${revision.number} 版`,
                  },
                  {
                    title: '修订时间',
                    width: 148,
                    render: (_, revision) => displayTime(revision.createdAt),
                  },
                  {
                    title: '状态',
                    width: 118,
                    render: (_, revision) =>
                      revision.id === current.document.confirmedRevisionId ? (
                        <Tag color="success">已确认</Tag>
                      ) : (
                        '—'
                      ),
                  },
                  {
                    title: '操作',
                    width: 112,
                    className: 'knowledge-table-action',
                    render: (_, revision) =>
                      revision.id === current.revisionId ? (
                        <span className="muted">当前查看</span>
                      ) : (
                        <Button
                          type="link"
                          onClick={() =>
                            showRevision?.(
                              revision.id === current.document.headRevisionId
                                ? undefined
                                : revision.id,
                            )
                          }
                        >
                          查看修订
                        </Button>
                      ),
                  },
                ]}
              />
            )}
            {current.document.state === 'REVIEW' && (
              <Alert type="warning" title="治理依据需要重新核对" />
            )}
            {error && (
              <Alert id="knowledge-confirm-error" type="error" title={readErrorMessage(error)} />
            )}
            {!historic && (
              <footer className="knowledge-actions">
                {missing.length > 0 && (
                  <span id="knowledge-confirm-reason" className="knowledge-action-note">
                    确认前需补齐{missing.join('、')}
                  </span>
                )}
                <Space wrap>
                  {allowed(session, 'knowledge.edit') && (
                    <Button
                      id="knowledge-edit-document"
                      aria-describedby={error ? 'knowledge-confirm-error' : undefined}
                      type={approve && missing.length ? 'primary' : 'default'}
                      disabled={save.isPending}
                      onClick={() => {
                        setDraftPane('info');
                        setEditing(true);
                        setError(undefined);
                        requestAnimationFrame(() => form.focusField('title'));
                      }}
                    >
                      编辑草稿
                    </Button>
                  )}
                  {approve && (
                    <Button
                      type={missing.length ? 'default' : 'primary'}
                      loading={save.isPending}
                      disabled={Boolean(missing.length)}
                      aria-describedby={
                        missing.length
                          ? 'knowledge-confirm-reason'
                          : error
                            ? 'knowledge-confirm-error'
                            : undefined
                      }
                      onClick={confirmRevision}
                    >
                      确认文档
                    </Button>
                  )}
                  {current.document.state === 'CONFIRMED' && allowed(session, 'releases.view') && (
                    <Button
                      type="primary"
                      onClick={() =>
                        navigate(
                          '/releases?' +
                            queryString({
                              source,
                              documentId: current.document.id,
                              prepare: 1,
                            }),
                        )
                      }
                    >
                      核对发布准备
                    </Button>
                  )}
                </Space>
              </footer>
            )}
          </article>
        </>
      ) : (
        <Alert type="warning" title="当前无权创建知识文档" />
      )}
    </section>
  );
}

/**
 * 用准确修订区分重新选择前后的同一治理目标。
 */
function factKey(fact: KnowledgeFact) {
  return [fact.target.kind, fact.target.targetId, fact.revisionId].join(':');
}

/**
 * 下拉结果和已选依据共用名称，表说明自带类型提示。
 */
function factLabel(fact: KnowledgeFact) {
  return fact.target.kind === 'TABLE'
    ? fact.label
    : fact.label + ' · ' + factKindNames[fact.target.kind];
}

/**
 * 根据已保存内容反馈确认前缺项，服务端仍核对真实依据和版本。
 */
function confirmationNeeds(current: KnowledgeDocument) {
  const needs: string[] = [];
  if (!current.content.purpose.trim()) needs.push('用途');
  if (!current.content.questions.length) needs.push('代表性问题');
  if (current.content.sections.some(({ body }) => !body.trim())) needs.push('章节正文');
  if (
    current.content.sections.some(
      (_, index) => !current.references.some((ref) => ref.selected && ref.sectionIndex === index),
    )
  )
    needs.push('逐节治理依据');
  return needs;
}

/**
 * 使用显式字段顺序比较草稿，切换时不会把表单注册次序当成修改。
 */
function draftKey(values: Draft) {
  return JSON.stringify([
    values.title,
    values.purpose,
    values.exclusions,
    values.questions,
    [...(values.requiredDocuments ?? [])].sort(),
    values.sections?.map(({ title, body, editorNote, referenceKeys }) => [
      title,
      body,
      editorNote ?? '',
      referenceKeys ?? [],
    ]),
  ]);
}
