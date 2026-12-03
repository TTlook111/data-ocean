import { DatabaseOutlined } from '@ant-design/icons';
import { Button, Empty } from 'antd';
import { useNavigate } from 'react-router';
import { ApiError } from '../../shared/api';
import { LoadingStatus } from '../../shared/LoadingIndicator';
import { ReadAccessDenied, ReadFailure } from '../../shared/Records';
import { useSession } from '../../shared/session';
import { useFirstSourceRegistration } from '../datasource/useFirstSourceRegistration';
import type { DashboardRange, DashboardReport } from './types';
import type { useOverview } from './useOverview';
import './overview-state.css';

/**
 * 身份权限或统计接口明确拒绝访问时，路由与看板正文共用同一提示。
 */
export function OverviewAccessDenied() {
  const navigate = useNavigate();
  return (
    <div className="overview-state">
      <ReadAccessDenied title="当前无权查看此看板">
        {/* 账号信息只读取本人资料，路由拒绝和统计接口拒绝都可以返回。 */}
        <Button onClick={() => navigate('/account')}>返回账号信息</Button>
      </ReadAccessDenied>
    </div>
  );
}

/**
 * 五个按来源统计的看板共用请求状态；有统计范围的零值仍由各自图表展示。
 */
export function OverviewState<R extends DashboardReport<DashboardRange>>({
  view,
}: {
  /** 当前页面的统计快照、已选来源及原请求的恢复动作。 */
  view: ReturnType<typeof useOverview<DashboardRange, R>>;
}) {
  const { data, report, sourceUnavailable, chooseSource } = view;
  const session = useSession();
  const navigate = useNavigate();
  const noSources = data?.total === null;
  const { firstSource } = useFirstSourceRegistration(session, noSources);

  if (report.error instanceof ApiError && report.error.code === 403003) {
    // 权限不足使用服务端的明确业务码，避免将范围为空或来源消失解释成权限拒绝。
    return <OverviewAccessDenied />;
  }
  if (sourceUnavailable) {
    // 选定源失效时回到当前可见范围。
    return (
      <div className="overview-state" role="status">
        <span className="overview-source-icon" aria-hidden="true">
          <DatabaseOutlined />
        </span>
        <h2>所选数据源不可用</h2>
        <Button onClick={() => chooseSource('')}>查看全部可见数据源</Button>
      </div>
    );
  }
  if (noSources) {
    // 沿用数据源管理的简洁空态，按钮和提示整体居中。
    return (
      <div className="overview-state overview-empty" role="status">
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无可统计的数据源">
          {firstSource && <Button onClick={() => navigate('/datasources')}>前往数据源管理</Button>}
        </Empty>
      </div>
    );
  }
  if (report.error) {
    // 保留接口可披露的错误原因，重新读取沿用当前源和日期。
    return (
      <div className="overview-state">
        <ReadFailure
          title="暂时无法读取统计"
          error={report.error}
          retryLabel="重新读取"
          retry={() => void report.refetch({ cancelRefetch: false })}
        />
      </div>
    );
  }
  if (report.isPending) {
    // 首次读取用原有等待控件，占用与最终状态相同的结果区域。
    return (
      <div className="overview-state">
        <LoadingStatus>正在读取统计</LoadingStatus>
      </div>
    );
  }
  return null;
}
