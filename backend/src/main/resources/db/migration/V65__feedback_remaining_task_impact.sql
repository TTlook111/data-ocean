-- 已取消的关联修复仍可保留必须接续的影响，接续后清除此待办。
ALTER TABLE fb_issue_task ADD COLUMN remaining_impact VARCHAR(1000) NULL;
