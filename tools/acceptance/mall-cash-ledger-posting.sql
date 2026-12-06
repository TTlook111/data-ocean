-- 仅供合成商城验收库。报表本来只保存成功支付和成功退款的入账事件。
-- 执行前通过原始成功记录和有符号流水核对报表口径，再暴露可治理的状态值。
SET @add_posting_state = IF(
    EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'mall_cash_ledger'
          AND column_name = 'posting_state'
    ),
    'DO 0',
    'ALTER TABLE mall_cash_ledger ADD COLUMN posting_state VARCHAR(12) NOT NULL DEFAULT ''POSTED'''
);
PREPARE add_posting_state FROM @add_posting_state;
EXECUTE add_posting_state;
DEALLOCATE PREPARE add_posting_state;
