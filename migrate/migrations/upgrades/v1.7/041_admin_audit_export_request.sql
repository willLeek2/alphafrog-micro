-- 平台 05：审计导出申请表。批准后才生成文件；本表允许更新申请状态。
--
-- 由 migrate.py 扫描 v1.7 目录后自动执行。迁移管理器把整份文件包在一个事务里提交，
-- 脚本内不写事务控制语句。手工回退用
-- rollbacks/v1.7/041_admin_audit_export_request_down.sql。
-- 可重复执行：建表、建索引都带 IF NOT EXISTS。

CREATE TABLE IF NOT EXISTS alphafrog_admin_audit_export_request (
    id BIGSERIAL PRIMARY KEY,
    request_id VARCHAR(64) NOT NULL UNIQUE,
    applicant_id VARCHAR(64) NOT NULL,
    applicant_username VARCHAR(128) NOT NULL,
    range_start TIMESTAMPTZ NOT NULL,
    range_end TIMESTAMPTZ NOT NULL,
    reason TEXT NOT NULL DEFAULT '',
    status VARCHAR(16) NOT NULL,
    reviewed_by VARCHAR(128),
    reviewed_at TIMESTAMPTZ,
    record_count INTEGER,
    file_path TEXT,
    file_expires_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_admin_audit_export_request_applicant_created
    ON alphafrog_admin_audit_export_request(applicant_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_admin_audit_export_request_status_created
    ON alphafrog_admin_audit_export_request(status, created_at DESC);

COMMENT ON TABLE alphafrog_admin_audit_export_request IS '审计导出申请：待审批 / 已批准 / 已拒绝';
COMMENT ON COLUMN alphafrog_admin_audit_export_request.status IS 'PENDING / APPROVED / REJECTED';
COMMENT ON COLUMN alphafrog_admin_audit_export_request.file_path IS '批准后生成的本机 CSV 路径';
