-- 单独记录固定规则实际执行语句和参数的不可逆凭据，不向模型暴露参考条件。
ALTER TABLE kn_release_validation_result ADD COLUMN reference_fingerprint BINARY(32) NULL;

-- 每道已审核题的自然语言问数只绑定一个独立轮次，固定规则答案不进问数请求。
CREATE TABLE kn_query_check (
    question_id BIGINT UNSIGNED PRIMARY KEY,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    outcome VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NULL,
    completed_at DATETIME(3) NULL,
    UNIQUE KEY uk_kn_query_check_request (request_id),
    CONSTRAINT fk_kn_query_check_question FOREIGN KEY (question_id) REFERENCES kn_release_validation_result(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
