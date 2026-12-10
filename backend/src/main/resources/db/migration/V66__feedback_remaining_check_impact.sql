-- 取消必要核查后，依赖环节继续等待同一影响被接续。
ALTER TABLE fb_issue_knowledge_check ADD COLUMN remaining_impact VARCHAR(1000) NULL;
