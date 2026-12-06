-- 用于合成商城验收库。调用前核对 SKU 编号唯一、报告行都可关联到商品。
-- 保留已有月份编码和统计粒度；DATE 字段按自然月首日承载，件数不会被重新聚合。
SET @add_category = IF(
    EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'mall_sku_stock_report' AND column_name = 'category'
    ),
    'DO 0',
    'ALTER TABLE mall_sku_stock_report ADD COLUMN category VARCHAR(20) NULL'
);
PREPARE add_category FROM @add_category;
EXECUTE add_category;
DEALLOCATE PREPARE add_category;

SET @add_report_day = IF(
    EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'mall_sku_stock_report' AND column_name = 'report_day'
    ),
    'DO 0',
    'ALTER TABLE mall_sku_stock_report ADD COLUMN report_day DATE NULL'
);
PREPARE add_report_day FROM @add_report_day;
EXECUTE add_report_day;
DEALLOCATE PREPARE add_report_day;

-- 每条 SKU 月报记录与一条 SKU 主数据对应，避免因关联使销量重复。
START TRANSACTION;
UPDATE mall_sku_stock_report report
JOIN mall_sku sku ON sku.sku_code = report.sku_code
SET report.category = sku.category,
    report.report_day = CAST(CONCAT(report.report_month, '-01') AS DATE)
WHERE NOT (report.category <=> sku.category)
   OR NOT (report.report_day <=> CAST(CONCAT(report.report_month, '-01') AS DATE));
COMMIT;

SET @confirm_required = IF(
    EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'mall_sku_stock_report'
          AND column_name IN ('category', 'report_day') AND is_nullable = 'YES'
    ),
    'ALTER TABLE mall_sku_stock_report MODIFY COLUMN category VARCHAR(20) NOT NULL, MODIFY COLUMN report_day DATE NOT NULL',
    'DO 0'
);
PREPARE confirm_required FROM @confirm_required;
EXECUTE confirm_required;
DEALLOCATE PREPARE confirm_required;
