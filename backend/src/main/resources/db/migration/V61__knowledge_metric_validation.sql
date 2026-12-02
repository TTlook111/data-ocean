-- 数值题保留独立逐日实测和参数化查询模板，原计数运行仍按原字段回看。
ALTER TABLE kn_release_validation_result
    ADD COLUMN actual_metric JSON NULL AFTER actual_count,
    MODIFY COLUMN statement_text TEXT NULL;
