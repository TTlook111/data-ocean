-- 由反馈、办理范围和章节定位实际受影响条目，旧范围保留供追溯。
CREATE TABLE fb_issue_knowledge_chapter (
    issue_id BIGINT UNSIGNED NOT NULL,
    scope_version INT UNSIGNED NOT NULL,
    document_id BIGINT UNSIGNED NOT NULL,
    chapter_index INT UNSIGNED NOT NULL,
    baseline_revision_id BIGINT UNSIGNED NOT NULL,
    confirmed_revision_id BIGINT UNSIGNED NULL,
    binding_id BIGINT UNSIGNED NULL,
    PRIMARY KEY (issue_id, scope_version, document_id, chapter_index),
    CONSTRAINT fk_fb_chapter_issue FOREIGN KEY (issue_id) REFERENCES fb_issue(id),
    CONSTRAINT fk_fb_chapter_document FOREIGN KEY (document_id) REFERENCES kn_document(id),
    CONSTRAINT fk_fb_chapter_baseline FOREIGN KEY (baseline_revision_id) REFERENCES kn_document_revision(id),
    CONSTRAINT fk_fb_chapter_reviewed FOREIGN KEY (confirmed_revision_id) REFERENCES kn_document_revision(id),
    CONSTRAINT fk_fb_chapter_binding FOREIGN KEY (binding_id) REFERENCES kn_release_binding(id)
);

-- 每次提交处理结果冻结本轮生效集合，复验与历史不依赖随后变化的章节清单。
CREATE TABLE fb_issue_result_binding (
    issue_id BIGINT UNSIGNED NOT NULL,
    result_version INT UNSIGNED NOT NULL,
    binding_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (issue_id, result_version, binding_id),
    CONSTRAINT fk_fb_member_result FOREIGN KEY (issue_id, result_version) REFERENCES fb_issue_result(issue_id, version),
    CONSTRAINT fk_fb_member_binding FOREIGN KEY (binding_id) REFERENCES kn_release_binding(id)
);

ALTER TABLE fb_issue_knowledge_workflow
    DROP CHECK ck_fb_knowledge_workflow_route,
    DROP CHECK ck_fb_knowledge_workflow_step,
    ADD CONSTRAINT ck_fb_knowledge_workflow_route
        CHECK (route IN ('GOVERNANCE','KNOWLEDGE','EXISTING','TECHNICAL','SOURCE_DATA','EXPECTED')),
    ADD CONSTRAINT ck_fb_knowledge_workflow_step
        CHECK (step_code IN ('GOVERNANCE','DOCUMENT','RELEASE','EXISTING','VERIFY','CLOSE','EXPLAIN',
                            'HANDOFF','EXTERNAL_WAIT','EXTERNAL_VERIFY'));

ALTER TABLE fb_issue_knowledge_assignment
    DROP CHECK ck_fb_knowledge_assignment_step,
    ADD CONSTRAINT ck_fb_knowledge_assignment_step CHECK (step_code IN (
        'GOVERNANCE','DOCUMENT','RELEASE','EXISTING','VERIFY','HANDOFF','EXTERNAL_VERIFY'
    ));

-- 外部交接和实际修复分别记录，移交不等于修复已经生效。
CREATE TABLE fb_issue_external_handoff (
    issue_id BIGINT UNSIGNED NOT NULL,
    scope_version INT UNSIGNED NOT NULL,
    team_name VARCHAR(120) NOT NULL,
    ticket_reference VARCHAR(160) NOT NULL,
    accepted BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (issue_id, scope_version),
    CONSTRAINT fk_fb_handoff_issue FOREIGN KEY (issue_id) REFERENCES fb_issue(id)
);
