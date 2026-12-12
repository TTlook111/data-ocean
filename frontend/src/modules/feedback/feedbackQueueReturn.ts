/** 详情确认保存后，供同一次队列返回使用的状态。 */
export type FeedbackQueueChange = {
  /** 已办事项编号，防止旧详情的回执串到其他事项。 */
  issueId: string;
  /** 本次进入详情后首次办理前的状态。 */
  previousStatus: string;
  /** 最近一次办理后重新读取的实际状态。 */
  status: string;
};

/**
 * 通过详情的历史位置关联回执，离开页面重新打开时不复用旧回执。
 */
export function feedbackQueueReturnKey(detailKey: string) {
  return ['feedback-queue-return', detailKey] as const;
}
