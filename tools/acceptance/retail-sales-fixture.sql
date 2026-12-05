-- 仅在空的隔离合成业务库运行。流水以业务日入账，每行是独立销售或退款事项。
CREATE TABLE retail_product (
    product_id INT PRIMARY KEY,
    product_name VARCHAR(40) NOT NULL,
    category_name VARCHAR(40) NOT NULL
);

CREATE TABLE retail_sale_entry (
    entry_id INT PRIMARY KEY,
    product_id INT NOT NULL,
    business_day DATE NOT NULL,
    event_type VARCHAR(16) NOT NULL,
    posting_state VARCHAR(16) NOT NULL,
    quantity_delta INT NOT NULL,
    amount_delta DECIMAL(12, 2) NOT NULL,
    CONSTRAINT fk_retail_sale_product FOREIGN KEY (product_id) REFERENCES retail_product (product_id)
);

-- 类别筛选落在商品唯一主档。另一组标签用于构造真实的一对多放大风险。
CREATE TABLE retail_product_tag (
    product_id INT NOT NULL,
    tag_name VARCHAR(40) NOT NULL,
    tag_group VARCHAR(40) NOT NULL,
    PRIMARY KEY (product_id, tag_name),
    CONSTRAINT fk_retail_tag_product FOREIGN KEY (product_id) REFERENCES retail_product (product_id)
);

INSERT INTO retail_product VALUES
    (1, '数据线', '配件'), (2, '充电头', '配件'), (3, '碳粉', '办公'), (4, '转接头', '配件');

-- 两条销售金额相同。部分退货扣数量和金额，差价退款只扣金额，全退净值为零。
INSERT INTO retail_sale_entry VALUES
    (1, 1, '2026-11-20', 'SALE', 'POSTED', 3, 60.00),
    (2, 1, '2026-11-20', 'SALE', 'POSTED', 2, 60.00),
    (3, 1, '2026-11-20', 'REFUND', 'POSTED', -1, -20.00),
    (4, 1, '2026-11-20', 'REFUND', 'POSTED', 0, -5.00),
    (5, 1, '2026-11-20', 'SALE', 'CANCELLED', 50, 1000.00),
    (6, 1, '2026-11-20', 'REFUND', 'PENDING', -2, -40.00),
    (7, 2, '2026-11-20', 'SALE', 'POSTED', 4, 100.00),
    (8, 2, '2026-11-20', 'REFUND', 'POSTED', -2, -50.00),
    (9, 2, '2026-11-20', 'SALE', 'POSTED', 3, 75.00),
    (10, 2, '2026-11-20', 'REFUND', 'POSTED', -1, -25.00),
    (11, 4, '2026-11-20', 'SALE', 'POSTED', 1, 30.00),
    (12, 4, '2026-11-20', 'REFUND', 'POSTED', -1, -30.00),
    (13, 3, '2026-11-20', 'SALE', 'POSTED', 8, 160.00),
    (14, 1, '2026-11-21', 'SALE', 'POSTED', 2, 45.00),
    (15, 2, '2026-11-21', 'SALE', 'POSTED', 1, 25.00),
    (16, 4, '2026-11-21', 'SALE', 'POSTED', 1, 30.00);

INSERT INTO retail_product_tag VALUES
    (1, '门店推荐', '促销'), (1, '线上推荐', '促销'),
    (2, '线上推荐', '促销'), (3, '办公耗材', '日常'),
    (4, '门店推荐', '促销'), (4, '会员推荐', '促销');
