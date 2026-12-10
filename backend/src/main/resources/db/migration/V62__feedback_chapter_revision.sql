-- 反馈章节建议独立分配模型，复用知识正文任务及其持久化回执。
INSERT INTO mdl_node_assignment (node_code,capability) VALUES ('feedback-chapter-revision','GENERATION');

ALTER TABLE kn_document_plan
    DROP CHECK ck_kn_plan_operation,
    ADD COLUMN feedback_issue_id BIGINT UNSIGNED NULL,
    ADD COLUMN feedback_document_id BIGINT UNSIGNED NULL,
    ADD KEY ix_kn_feedback_chapter (feedback_issue_id,feedback_document_id,suggestion_index,requested_by,id),
    ADD CONSTRAINT ck_kn_plan_operation CHECK (
        (feedback_issue_id IS NULL AND feedback_document_id IS NULL AND (
            (operation='PLAN' AND parent_plan_id IS NULL AND suggestion_index IS NULL AND applied_document_id IS NULL
                AND question_document_id IS NULL AND question_revision_id IS NULL)
            OR (operation='WRITE' AND parent_plan_id IS NOT NULL AND suggestion_index IS NOT NULL
                AND question_document_id IS NULL AND question_revision_id IS NULL)
            OR (operation='QUESTION' AND parent_plan_id IS NULL AND suggestion_index IS NULL AND applied_document_id IS NULL
                AND question_document_id IS NOT NULL AND question_revision_id IS NOT NULL)
        ))
        OR (operation='FEEDBACK_WRITE' AND feedback_issue_id IS NOT NULL AND feedback_document_id IS NOT NULL
            AND parent_plan_id IS NULL AND suggestion_index IS NOT NULL
            AND question_document_id IS NULL AND question_revision_id IS NULL)
    );
