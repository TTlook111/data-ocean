-- 只在隔离 PostgreSQL 的零售验收 Schema 运行。保留同名表和同一题目，用独有流水识别串源。
INSERT INTO retail_sale_entry (
    entry_id, product_id, business_day, event_type, posting_state, quantity_delta, amount_delta
)
VALUES (17, 1, DATE '2026-11-20', 'SALE', 'POSTED', 2, 50.00);
