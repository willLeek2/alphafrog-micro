-- 平台 05：人工操作审计表（只允许新增）。应用账号的查询和插入授权由发布单里的运维步骤执行，
-- 本脚本不创建数据库角色、不写授权语句、不改表属主。
--
-- 由 migrate.py 扫描 v1.7 目录后自动执行。迁移管理器把整份文件包在一个事务里提交，
-- 脚本内不写事务控制语句。手工回退用
-- rollbacks/v1.7/040_admin_operation_audit_down.sql。
-- 可重复执行：建表、建索引都带 IF NOT EXISTS。

CREATE TABLE IF NOT EXISTS alphafrog_admin_operation_audit (
    id BIGSERIAL PRIMARY KEY,
    audit_id VARCHAR(64) NOT NULL UNIQUE,
    operator_id VARCHAR(64) NOT NULL,
    operator_username VARCHAR(128) NOT NULL,
    entry VARCHAR(16) NOT NULL,
    action VARCHAR(64) NOT NULL,
    target_type VARCHAR(32) NOT NULL,
    target_id VARCHAR(128) NOT NULL DEFAULT '',
    result VARCHAR(16) NOT NULL,
    detail_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    retention_days INTEGER NOT NULL,
    expire_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_admin_operation_audit_operator_created
    ON alphafrog_admin_operation_audit(operator_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_admin_operation_audit_action_created
    ON alphafrog_admin_operation_audit(action, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_admin_operation_audit_target_created
    ON alphafrog_admin_operation_audit(target_type, target_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_admin_operation_audit_expire_at
    ON alphafrog_admin_operation_audit(expire_at);

COMMENT ON TABLE alphafrog_admin_operation_audit IS '管理后台人工操作审计（只插入，到期按 expire_at 由独立清理账号删除）';
COMMENT ON COLUMN alphafrog_admin_operation_audit.audit_id IS '应用生成的 32 位十六进制审计编号';
COMMENT ON COLUMN alphafrog_admin_operation_audit.entry IS '入口：ADMIN / CONSOLE / USER';
COMMENT ON COLUMN alphafrog_admin_operation_audit.action IS '操作类型，见 AdminOperationActions';
COMMENT ON COLUMN alphafrog_admin_operation_audit.result IS '结果：SUCCESS / DENIED / FAILED';
COMMENT ON COLUMN alphafrog_admin_operation_audit.retention_days IS '写入当时生效的保留天数';
COMMENT ON COLUMN alphafrog_admin_operation_audit.expire_at IS '到期时间 = created_at + retention_days';
