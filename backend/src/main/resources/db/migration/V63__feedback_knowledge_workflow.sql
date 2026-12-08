-- 事项负责人仍由原事项保存，知识办理目标与环节分派各有明确身份。
CREATE TABLE fb_issue_knowledge_workflow (
    issue_id BIGINT UNSIGNED PRIMARY KEY,
    scope_version INT UNSIGNED NOT NULL,
    route VARCHAR(16) CHARACTER SET ascii NOT NULL,
    step_code VARCHAR(16) CHARACTER SET ascii NOT NULL,
    object_id BIGINT UNSIGNED NULL,
    fact_kind VARCHAR(24) CHARACTER SET ascii NULL,
    fact_target_id BIGINT UNSIGNED NULL,
    fact_revision_id BIGINT UNSIGNED NULL,
    document_id BIGINT UNSIGNED NULL,
    document_revision_id BIGINT UNSIGNED NULL,
    chapter_index INT UNSIGNED NULL,
    CONSTRAINT fk_fb_knowledge_workflow_issue FOREIGN KEY (issue_id) REFERENCES fb_issue(id),
    CONSTRAINT ck_fb_knowledge_workflow_route CHECK (route IN ('GOVERNANCE','KNOWLEDGE')),
    CONSTRAINT ck_fb_knowledge_workflow_step CHECK (step_code IN ('GOVERNANCE','DOCUMENT','RELEASE','VERIFY','CLOSE'))
);

CREATE TABLE fb_issue_knowledge_assignment (
    issue_id BIGINT UNSIGNED NOT NULL,
    step_code VARCHAR(16) CHARACTER SET ascii NOT NULL,
    handler_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (issue_id,step_code),
    KEY ix_fb_knowledge_assignment_handler (handler_id,issue_id,step_code),
    CONSTRAINT fk_fb_knowledge_assignment_work FOREIGN KEY (issue_id) REFERENCES fb_issue_knowledge_workflow(issue_id),
    CONSTRAINT fk_fb_knowledge_assignment_user FOREIGN KEY (handler_id) REFERENCES iam_user(id),
    CONSTRAINT ck_fb_knowledge_assignment_step CHECK (step_code IN ('GOVERNANCE','DOCUMENT','RELEASE','VERIFY'))
);

-- 补充核查保存事实证据，必要时在指定环节等待，独立修复继续用原任务表。
CREATE TABLE fb_issue_knowledge_check (
    issue_id BIGINT UNSIGNED NOT NULL,
    check_id INT UNSIGNED NOT NULL,
    scope_version INT UNSIGNED NOT NULL,
    handler_id BIGINT UNSIGNED NOT NULL,
    required_step VARCHAR(16) CHARACTER SET ascii NULL,
    scope_text VARCHAR(600) NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'OPEN',
    result_text VARCHAR(1000) NULL,
    PRIMARY KEY (issue_id,check_id),
    KEY ix_fb_check_handler (handler_id,state,issue_id),
    CONSTRAINT fk_fb_check_issue FOREIGN KEY (issue_id) REFERENCES fb_issue(id),
    CONSTRAINT fk_fb_check_handler FOREIGN KEY (handler_id) REFERENCES iam_user(id),
    CONSTRAINT ck_fb_check_state CHECK (state IN ('OPEN','SUBMITTED','CANCELLED'))
);

-- 分派及核查证据继续使用原事项的版本化记录。
ALTER TABLE fb_issue_activity
    DROP CHECK ck_fb_activity_kind,
    ADD CONSTRAINT ck_fb_activity_kind CHECK (action IN (
        'ASSIGNED','REVIEWED','RESULT_SUBMITTED','VERIFIED','RECHECK_FAILED','CLOSED',
        'TASK_ADDED','TASK_ASSIGNED','TASK_REVIEWED','TASK_NO_CHANGE','TASK_CANCELLED','TASK_RESTORED',
        'SOURCE_FOLLOW_UP','SOURCE_WAITING','TECHNICAL_FOLLOW_UP','TECHNICAL_WAITING',
        'SUPPLEMENT_ASKED','SUPPLEMENT_ADDED','SUPPLEMENT_ENDED',
        'MERGED','MEMBER_ADDED','UNMERGED','MEMBER_REMOVED','REOPENED',
        'STEP_ASSIGNED','STEP_COMPLETED','CHECK_ASSIGNED','CHECK_SUBMITTED','CHECK_CANCELLED'
    ));
