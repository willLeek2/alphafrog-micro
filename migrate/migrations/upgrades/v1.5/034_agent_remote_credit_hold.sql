-- 预扣和结算直接修改 alphafrog_user.credit。
-- 用户看到的剩余是这个总额减去已完成运行的已用金额。
-- 下面这张表保存每种操作成功之后的防重复记录。失败不写记录。
-- 已用金额继续由已完成运行统计。同一种操作里防重复编号唯一。
-- 并发提交时只有一次能写入记录并改总额。
-- 本脚本不写事务控制语句，由迁移执行器把整份文件放进同一个事务。

DROP TABLE IF EXISTS alphafrog_agent_remote_credit_balance;

CREATE TABLE IF NOT EXISTS alphafrog_agent_remote_credit_receipt (
    operation VARCHAR(16) NOT NULL,
    idempotency_key TEXT NOT NULL,
    user_id BIGINT NOT NULL,
    debit_amount INTEGER,
    charged_amount INTEGER,
    settled_amount INTEGER,
    remaining_credits INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT alphafrog_agent_remote_credit_receipt_pk PRIMARY KEY (operation, idempotency_key),
    CONSTRAINT alphafrog_agent_remote_credit_receipt_remaining_non_negative
        CHECK (remaining_credits >= 0),
    CONSTRAINT alphafrog_agent_remote_credit_receipt_shape CHECK (
        (operation = 'DEBIT'
            AND debit_amount IS NOT NULL
            AND debit_amount >= 1
            AND charged_amount IS NULL
            AND settled_amount IS NULL)
        OR
        (operation = 'SETTLE'
            AND debit_amount IS NULL
            AND charged_amount IS NOT NULL
            AND charged_amount >= 0
            AND settled_amount IS NOT NULL
            AND settled_amount >= 0)
    )
);

COMMENT ON TABLE alphafrog_agent_remote_credit_receipt IS
    '预扣或结算成功后的防重复记录。同一种操作里，防重复编号只能成功一次。失败不写这张表。记录里的剩余是成功之后用户看到的剩余。';
