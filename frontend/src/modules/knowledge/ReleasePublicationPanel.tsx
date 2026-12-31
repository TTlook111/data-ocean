import { Alert, Button, Modal, Space, Table, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { api, ApiError } from '../../shared/api';
import { displayTime, ReadState } from '../../shared/Records';
import { useSession } from '../../shared/session';
import { versionAvailabilityLabels } from './types';
import { useReleaseCommand } from './useReleaseCommand';

/**
 * 正式绑定中的确切发布、文档、索引和当前可用性。
 */
export type PublishedVersion = {
  /** 本次发布的确切绑定编号。 */
  id: string;
  /** 版本所属的知识使用范围。 */
  scopeId: string;
  /** 本次实际发布的原批次。 */
  batchId: string;
  /** 产生该版本的发布准备任务。 */
  taskId: string;
  /** 发布所依据的稳定文档编号。 */
  documentId: string;
  /** 发布时固定的文档修订编号。 */
  documentRevisionId: string;
  /** 供人工对账的文档修订序号。 */
  revision: number;
  /** 发布时的文档标题。 */
  title: string;
  /** 形成当前版本的候选编号。 */
  candidateId: string;
  /** 已完成的确切索引构建。 */
  buildId: string;
  /** 通过发布门槛的验证运行。 */
  validationId: string;
  /** 构建所使用的向量模型修订。 */
  embeddingRevisionId: string;
  /** 当前绑定所指向的向量集合。 */
  collection: string;
  /** 实际执行发布的人员。 */
  publishedBy: string;
  /** 版本切换完成的时间。 */
  switchedAt: string;
  /** 最近一次核实发布结果的时间。 */
  verifiedAt: string | null;
  /** 该版本涉及的业务对象。 */
  objects: string[];
  /** 按当前使用限制判定的可用状态。 */
  availability: keyof typeof versionAvailabilityLabels;
};

/**
 * 历史发布版本与实际当前版本分别回读。
 */
export type PublicationOutcome = {
  /** 发布切换与核实进度。 */
  state: string;
  /** 该任务原来发布的确切版本。 */
  published: PublishedVersion | null;
  /** 当前实际生效的版本。 */
  active: PublishedVersion | null;
  /** 可对照的直接上一版。 */
  previous: PublishedVersion | null;
  /** 当前需要处理的发布异常。 */
  issue: string | null;
  /** 本人仍可核实该来源的完整索引和正文。 */
  canReconcile: boolean;
};

/**
 * 提交确认绑定的预检事实，不从页面状态推测已经生效。
 */
type PublicationPreview = {
  /** 本次预检的文档标题。 */
  title: string;
  /** 切换前的生效修订，首次发布时为空。 */
  beforeRevision: number | null;
  /** 本次将切换到的文档修订。 */
  targetRevision: number;
  /** 通过预检的候选版本。 */
  candidateId: string;
  /** 已核实可用的索引构建。 */
  buildId: string;
  /** 预检采用的验证运行。 */
  runId: string;
  /** 预检实际核实的索引片段数。 */
  verifiedChunks: number;
  /** 与本次目标及依据绑定的确认凭据。 */
  reviewToken: string;
};

/**
 * 列表、结果与版本详情沿用同一实际状态。
 */
export function VersionAvailability({
  version,
}: {
  /** 需要展示当前可用状态的版本。 */
  version: PublishedVersion;
}) {
  return (
    <Tag
      color={
        version.availability === 'AVAILABLE'
          ? 'success'
          : ['PAUSED', 'WITHDRAWN'].includes(version.availability)
            ? 'error'
            : version.availability === 'SUPERSEDED'
              ? undefined
              : 'warning'
      }
    >
      {versionAvailabilityLabels[version.availability]}
    </Tag>
  );
}

/**
 * 从任务首屏核对本次发布和当前入口。
 */
export function PublicationResult({
  outcome,
}: {
  /** 发布服务返回的切换与核实结果。 */
  outcome: PublicationOutcome;
}) {
  const { published, active, issue } = outcome;
  if (!published) {
    return issue ? <Alert showIcon type="warning" title={issue} /> : null;
  }
  return (
    <section className="knowledge-build-section" aria-label="本次发布结果">
      {/* 本次冻结版本与之后的实际生效状态独立显示。 */}
      <h2 id="publication-result-title" tabIndex={-1}>
        本次发布结果
      </h2>
      <span className="muted">
        切换提交 {displayTime(published.switchedAt)}
        {published.verifiedAt ? ' · 实际入口核实 ' + displayTime(published.verifiedAt) : ''}
      </span>
      <Table<PublishedVersion>
        size="middle"
        rowKey="id"
        pagination={false}
        scroll={{ x: 540 }}
        dataSource={[published]}
        columns={[
          { title: '文档', dataIndex: 'title', ellipsis: true },
          {
            title: '本次发布',
            width: 154,
            render: (_, row) => (
              <Space size={6} wrap>
                <span>r{row.revision}</span>
                {['SUPERSEDED', 'WITHDRAWN'].includes(row.availability) && (
                  <VersionAvailability version={row} />
                )}
              </Space>
            ),
          },
          { title: '当前生效', width: 108, render: () => (active ? 'r' + active.revision : '—') },
          {
            title: '当前可用性',
            width: 146,
            render: () => (active ? <VersionAvailability version={active} /> : '—'),
          },
        ]}
      />
      {issue && <Alert showIcon type="warning" title={issue} />}
    </section>
  );
}

/**
 * 确认弹窗沿用任务位置及原命令核实机制。
 */
export function PublishReleaseDialog({
  source,
  id,
  path,
  version,
  ready,
  close,
  refresh,
}: {
  /** 当前发布任务的来源。 */
  source: string;
  /** 待发布的任务编号。 */
  id: string;
  /** 该任务的预检与发布接口。 */
  path: string;
  /** 预检要求的任务并发版本。 */
  version: number;
  /** 该任务是否已经具备发起发布预检的条件。 */
  ready: boolean;
  /** 退出发布确认。 */
  close: () => void;
  /** 操作完成后重新读取任务及生效版本。 */
  refresh: () => Promise<unknown>;
}) {
  const session = useSession();
  const [baseline] = useState(version);
  const preview = useQuery({
    queryKey: ['release-publish-preview', source, id, baseline],
    queryFn: async () => {
      // 没有可核实的片段和确认凭据时，不显示“全部通过”。
      const result = await api<PublicationPreview>(path + '/impact-preview', {
        method: 'POST',
        body: { action: 'PUBLISH', expectedVersion: baseline },
      });
      if (
        !result.reviewToken ||
        !Number.isInteger(result.verifiedChunks) ||
        result.verifiedChunks < 1
      ) {
        throw new Error('发布核对结果不完整，请重新加载');
      }
      return result;
    },
    refetchOnMount: 'always',
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
  const command = useReleaseCommand({
    key: 'dataocean:publish:' + session.userId + ':' + source + ':' + id,
    path: path + '/publish',
    operationCode: 'releases.publish',
    parse: (payload) => {
      // 核实和重试只能使用原编号及原核对凭据。
      const value = payload as Record<string, unknown>;
      return typeof value.expectedVersion === 'number' && typeof value.reviewToken === 'string'
        ? { expectedVersion: value.expectedVersion, reviewToken: value.reviewToken }
        : undefined;
    },
    committed: async () => {
      await refresh();
      close();
    },
    conflict: () => {
      // 只读最新事实，旧确认不会自动切换到新版本。
      void preview.refetch();
      void refresh();
    },
  });
  const result = preview.data;
  const rejected =
    preview.error instanceof ApiError &&
    [403003, 409001, 409002, 409005, 409301, 409302].includes(preview.error.code)
      ? preview.error.message
      : null;
  const blocked =
    !ready || version !== baseline || preview.isFetching || !!preview.error || !result;

  return (
    <Modal
      open
      centered
      width={700}
      title="确认整批发布"
      okText={command.pending ? command.action : '确认发布'}
      confirmLoading={command.busy}
      okButtonProps={{ disabled: !command.pending && blocked }}
      onCancel={() => {
        // 在途结果仍可核实，提交中不关闭原操作。
        if (!command.busy) close();
      }}
      onOk={() => {
        if (command.pending) command.resolve();
        else if (result && !blocked)
          command.submit({ expectedVersion: baseline, reviewToken: result.reviewToken });
      }}
    >
      {/* 与原型一致，在同一确认窗口给出范围、候选与验证结果。 */}
      {/* 索引暂时无法核实时只重读当前预检，不代用户提交发布或采用新任务版本。 */}
      {rejected && (
        <Alert
          type="warning"
          showIcon
          title="发布检查未通过"
          description={rejected}
          action={
            preview.error instanceof ApiError &&
            preview.error.code === 409302 &&
            version === baseline &&
            ready &&
            !command.pending && (
              <Button
                size="small"
                loading={preview.isFetching}
                onClick={() => void preview.refetch()}
              >
                重新核对
              </Button>
            )
          }
        />
      )}
      {!rejected && (
        <ReadState
          loading={preview.isPending}
          error={preview.error}
          retry={() => void preview.refetch()}
        >
          {result && (
            <section className="knowledge-build-section" aria-label="发布检查结果">
              <dl className="knowledge-publication-preview">
                <div>
                  <dt>本批范围</dt>
                  <dd>
                    {result.title} · r{result.targetRevision}
                  </dd>
                </div>
                <div>
                  <dt>生效版本</dt>
                  <dd>
                    {result.beforeRevision ? 'r' + result.beforeRevision : '首次发布'} → r
                    {result.targetRevision}
                  </dd>
                </div>
                <div>
                  <dt>固定候选</dt>
                  <dd>{result.candidateId}</dd>
                </div>
                <div>
                  <dt>验证结果</dt>
                  <dd>全部通过 · {result.verifiedChunks} 个片段已核实</dd>
                </div>
              </dl>
              <Alert type="info" showIcon title="本批范围整体切换，现有使用限制继续生效。" />
            </section>
          )}
        </ReadState>
      )}
      {/* 本次发布会先推进任务版本，等生效入口回读结束再判断是否发生外部冲突。 */}
      {version !== baseline && !command.pending && !command.busy && (
        <Alert type="warning" showIcon title="任务已变化，请关闭窗口后重新核对。" />
      )}
      {command.note && (
        <Alert type={command.pending ? 'warning' : 'error'} showIcon title={command.note} />
      )}
    </Modal>
  );
}
