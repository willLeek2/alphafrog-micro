-- Python 沙箱服务把任务与工作区状态从本地单文件迁入主库：任务表按操作号唯一识别重复提交，
-- 租约两字段只放在任务表上；工作区表按运行号唯一保证一个 run 一个工作区，封存是工作区的一种状态。
CREATE TABLE IF NOT EXISTS alphafrog_sandbox_task (
    task_id                  UUID PRIMARY KEY,
    operation_id             TEXT UNIQUE,
    status                   TEXT NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELED')),
    request                  JSONB,
    request_fingerprint      TEXT,
    result                   JSONB,
    error                    TEXT,
    resource_usage           JSONB,
    retryable                BOOLEAN,
    effective_output_limits  JSONB,
    runtime_image_ref        TEXT,
    container_identity       JSONB,
    container_id             TEXT,
    cancel_requested         BOOLEAN NOT NULL DEFAULT FALSE,
    cancel_reason            TEXT,
    workspace_id             UUID,
    run_id                   TEXT,
    owner_instance_id        TEXT,
    lease_expires_at         TIMESTAMPTZ,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at               TIMESTAMPTZ,
    finished_at              TIMESTAMPTZ
);
COMMENT ON TABLE alphafrog_sandbox_task IS
    'Python 沙箱任务：状态、结果与租约。operation_id 唯一，同一操作号重复提交返回同一行；'
    '取消比创建先到时登记的已取消任务没有请求体（request 为空）';

-- 排队中的任务：并发计数、启动扫描、从队列取任务共用
CREATE INDEX IF NOT EXISTS idx_sbtask_queued
    ON alphafrog_sandbox_task (created_at)
    WHERE status = 'QUEUED';
-- 同一工作区的在途任务：工作区删除或标脏时把其他排队任务一并记为失败
CREATE INDEX IF NOT EXISTS idx_sbtask_ws_live
    ON alphafrog_sandbox_task (workspace_id)
    WHERE status IN ('QUEUED', 'RUNNING');
-- 运行中且租约到期：失联实例的清理扫描
CREATE INDEX IF NOT EXISTS idx_sbtask_lease
    ON alphafrog_sandbox_task (lease_expires_at)
    WHERE status = 'RUNNING';

CREATE TABLE IF NOT EXISTS alphafrog_sandbox_workspace (
    workspace_id             UUID PRIMARY KEY,
    run_id                   TEXT NOT NULL UNIQUE,
    generation               TEXT NOT NULL DEFAULT '1',
    status                   TEXT NOT NULL CHECK (status IN ('ACTIVE', 'DIRTY', 'DELETING', 'DELETED', 'SEALED')),
    holder_task_id           UUID,
    dirtied_by_task_id       UUID,
    last_active_at           TIMESTAMPTZ,
    delete_idempotency_key   TEXT,
    deleted_at               TIMESTAMPTZ,
    seal_idempotency_key     TEXT,
    sealed_at                TIMESTAMPTZ,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at        TIMESTAMPTZ
    -- 没有目录的封存行：status 为 SEALED 且 last_active_at 为空
);
COMMENT ON TABLE alphafrog_sandbox_workspace IS
    'Python 沙箱的跨调用持久工作区：run_id 全表唯一，一个 run 一个工作区、删除后不重建（行保留期内）；'
    '工作区自己不带租约，持有它的任务租约到期时在同一事务里标脏';
-- 未删除的工作区：到期扫描时按页读取候选工作区
CREATE INDEX IF NOT EXISTS idx_sbws_expiry
    ON alphafrog_sandbox_workspace (workspace_id)
    WHERE status <> 'DELETED';
