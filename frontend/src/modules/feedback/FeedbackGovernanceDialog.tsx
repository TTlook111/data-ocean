import { useQuery } from '@tanstack/react-query';
import { Alert, Input, Modal } from 'antd';
import { useContext, useRef, useState } from 'react';
import { api, mutation } from '../../shared/api';
import { ReadState, readErrorMessage } from '../../shared/Records';
import { SessionContext } from '../../shared/session';
import type { Candidate } from '../governance/GovernanceDiscoveryPanel';
import type { Item } from '../governance/types';
import type { KnowledgeFact } from '../knowledge/types';
import type { IssueDetail } from './types';

/**
 * 在反馈原位确认绑定的治理条目，只修改当前定义并保留确切依据。
 */
export function FeedbackGovernanceDialog({
  detail,
  target,
  close,
  confirmed,
}: {
  /** 本轮知识返工关联的事项。 */
  detail: IssueDetail;
  /** 需要修订的治理目标。 */
  target: KnowledgeFact['target'];
  /** 取消修改并返回原环节。 */
  close: () => void;
  /** 治理确认成功后更新章节依据。 */
  confirmed: () => Promise<unknown>;
}) {
  const source = detail.issue.sourceId;
  const base = '/governance/sources/' + source + '/objects/' + target.objectId;
  const derived = target.kind === 'METRIC' || target.kind === 'RELATION';
  const path = base + (derived ? '/candidates/' : '/items/' + target.kind + '/') + target.targetId;
  const session = useContext(SessionContext);
  const current = useQuery<Item | Candidate>({
    queryKey: ['feedback-governance-definition', source, target],
    queryFn: () => (derived ? api<Candidate>(path) : api<Item>(path)),
    retry: false,
  });
  const [draft, setDraft] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const attempt = useRef<
    | {
        /** 本次尝试绑定的业务版本。 */
        version: number | null;
        /** 本次修改的治理说明。 */
        text: string;
        /** 同一版本和内容重试使用的命令编号。 */
        id: string;
      }
    | undefined
  >(undefined);
  const record = current.data;
  const candidate = record && 'definition' in record ? record : undefined;
  const item = record && 'currentRevision' in record ? record : undefined;
  const definition = item?.currentRevision?.content;
  const key = target.kind === 'TABLE' ? 'purpose' : 'meaning';
  const original = candidate?.definition?.rule ?? definition?.[key] ?? '';
  const value = draft ?? original;
  const allowed = item
    ? item.actions.canEdit && item.actions.canConfirm && Boolean(definition)
    : Boolean(
        candidate?.definition &&
        session?.permissionCodes.includes('governance.edit') &&
        session.permissionCodes.includes('governance.confirm'),
      );

  /**
   * 正式治理接口继续校验来源、结构、权限和并发版本。
   */
  async function submit() {
    const text = value.trim();
    if (!allowed || !record || busy || !text || text === original.trim()) return;
    setBusy(true);
    setError('');
    try {
      if (candidate?.definition) {
        const { name, meaning, usage, metricRules, relationWindow, defaultMetric } =
          candidate.definition;
        await api<Candidate>(path, {
          method: 'PUT',
          body: {
            version: candidate.version,
            name,
            meaning,
            rule: text,
            usage,
            metricRules,
            relationWindow,
            defaultMetric,
            action: 'CONFIRM',
          },
        });
      } else if (item && definition) {
        if (attempt.current?.version !== item.version || attempt.current?.text !== text) {
          attempt.current = { version: item.version, text, id: crypto.randomUUID() };
        }
        await mutation(
          path + '/confirmations',
          'POST',
          {
            action: 'CONFIRM',
            precondition: {
              expectedVersion: item.version,
              expectedStructureRevisionId:
                item.structureBasis.columnRevisionId ?? item.structureBasis.objectRevisionId,
            },
            draft: { content: { ...definition, [key]: text } },
          },
          'governance.confirm',
          attempt.current.id,
        );
      }
      await confirmed();
    } catch (failure) {
      setError(readErrorMessage(failure instanceof Error ? failure : new Error('治理修订失败')));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      centered
      width={640}
      title="修改治理条目"
      rootClassName="feedback-dialog-root"
      className="feedback-reference-dialog"
      onCancel={busy ? undefined : close}
      onOk={() => void submit()}
      confirmLoading={busy}
      okText="确认治理修订"
      okButtonProps={{ disabled: !allowed || !value.trim() || value.trim() === original.trim() }}
    >
      <ReadState loading={current.isPending} error={current.error} retry={current.refetch}>
        {record && (
          <>
            <dl className="feedback-publication-facts">
              <div>
                <dt>治理条目</dt>
                <dd>
                  {candidate?.definition?.name ?? item?.displayName} · r
                  {item?.currentRevision?.revision ?? candidate?.version}
                </dd>
              </div>
              <div>
                <dt>当前定义</dt>
                <dd className="feedback-text">{original || '暂无定义'}</dd>
              </div>
              {detail.latestReview?.note && (
                <div>
                  <dt>核查结论</dt>
                  <dd className="feedback-text">{detail.latestReview.note}</dd>
                </div>
              )}
            </dl>
            {!allowed && <Alert type="warning" title="当前治理条目不可确认修订" />}
            {error && <Alert type="error" showIcon title={error} />}
            <label className="feedback-candidate-search">
              修订后的治理定义
              <Input.TextArea
                rows={3}
                maxLength={1000}
                disabled={!allowed || busy}
                value={value}
                onChange={(event) => setDraft(event.target.value)}
              />
            </label>
          </>
        )}
      </ReadState>
    </Modal>
  );
}
