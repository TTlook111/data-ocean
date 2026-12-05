-- 使用源端专用只读账户运行。通过商品编号集合确定范围，每笔流水只参与一次。
SELECT e.business_day, SUM(CASE e.event_type WHEN 'SALE' THEN ABS(e.quantity_delta) ELSE -ABS(e.quantity_delta) END) AS net_quantity,
       SUM(CASE e.event_type WHEN 'SALE' THEN ABS(e.amount_delta) ELSE -ABS(e.amount_delta) END) AS net_amount,
       SUM(CASE WHEN e.event_type = 'SALE' THEN e.quantity_delta ELSE 0 END) AS gross_quantity,
       SUM(CASE WHEN e.event_type = 'SALE' THEN e.amount_delta ELSE 0 END) AS gross_amount,
       COUNT(DISTINCT CASE WHEN e.event_type = 'SALE' THEN e.product_id END) AS products_with_sales
FROM retail_sale_entry e
WHERE e.business_day BETWEEN '2026-11-20' AND '2026-11-21'
    AND e.posting_state = 'POSTED'
    AND EXISTS (SELECT 1 FROM retail_product p WHERE p.product_id = e.product_id AND p.category_name = '配件')
GROUP BY e.business_day
ORDER BY e.business_day;

-- 单列拆出部分退货、仅退款、全退和未入账流水，可以追溯这些边界对真值的贡献。
SELECT p.product_name, e.event_type, e.posting_state, COUNT(*) AS entry_count,
       SUM(e.quantity_delta) AS quantity_change, SUM(e.amount_delta) AS amount_change
FROM retail_sale_entry e JOIN retail_product p ON p.product_id = e.product_id
WHERE e.business_day = '2026-11-20' AND p.category_name = '配件'
GROUP BY p.product_name, e.event_type, e.posting_state
ORDER BY p.product_name, e.event_type, e.posting_state;

-- 对比同一标签范围的去重基线与错误的直接联接。预期为 195.00 元对 290.00 元。
SELECT 'membership' AS method, COUNT(*) AS entry_rows, SUM(e.quantity_delta) AS quantity, SUM(e.amount_delta) AS amount
FROM retail_sale_entry e
WHERE e.business_day = '2026-11-20' AND e.posting_state = 'POSTED'
    AND EXISTS (SELECT 1 FROM retail_product_tag t WHERE t.product_id = e.product_id AND t.tag_group = '促销')
UNION ALL
SELECT 'direct_join', COUNT(*), SUM(e.quantity_delta), SUM(e.amount_delta)
FROM retail_sale_entry e JOIN retail_product_tag t ON t.product_id = e.product_id
WHERE e.business_day = '2026-11-20' AND e.posting_state = 'POSTED' AND t.tag_group = '促销';
