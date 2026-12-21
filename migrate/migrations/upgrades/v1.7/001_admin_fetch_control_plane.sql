-- 平台 01 抓取任务控制面：批次表加列、新增尝试表与事件表、历史任务回填历史尝试。
--
-- 由 migrate.py 扫描 v1.7 目录后自动执行。迁移管理器把整份文件包在一个事务里提交，
-- 脚本内不写事务控制语句。手工回退用
-- rollbacks/v1.7/001_admin_fetch_control_plane_down.sql。
-- 可重复执行：加列、建表、建索引都带 IF NOT EXISTS，历史回填只处理还没有尝试记录的任务。

-- 1. 批次表 alphafrog_admin_fetch_job 增加控制面字段（取消、停止、失败计数、预览上限）
ALTER TABLE alphafrog_admin_fetch_job
    ADD COLUMN IF NOT EXISTS cancelled_count INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS timeout_count INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS cancel_requested_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS cancel_mode VARCHAR(16),
    ADD COLUMN IF NOT EXISTS cancel_requested_by VARCHAR(128),
    ADD COLUMN IF NOT EXISTS stop_reason VARCHAR(64),
    ADD COLUMN IF NOT EXISTS stop_trigger VARCHAR(32),
    ADD COLUMN IF NOT EXISTS consecutive_failures INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS total_failures INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS stopped_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS preview_limit INT NOT NULL DEFAULT 20;

CREATE INDEX IF NOT EXISTS idx_admin_fetch_job_created_by_status
    ON alphafrog_admin_fetch_job(created_by, status);

-- 2. 新增尝试表 alphafrog_admin_fetch_attempt：记录每个任务每一次执行的尝试与错误信息。
-- 说明：本表不建到 alphafrog_admin_fetch_task 的外键约束。task_uuid 只是逻辑关联，
-- 删除批次时由后端代码先删尝试行再删任务行，避免历史数据或删除顺序导致外键报错。
CREATE TABLE IF NOT EXISTS alphafrog_admin_fetch_attempt (
    id BIGSERIAL PRIMARY KEY,
    attempt_uuid VARCHAR(64) NOT NULL UNIQUE,
    task_uuid VARCHAR(64) NOT NULL,
    job_uuid VARCHAR(64),
    attempt_no INT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    fetched_items_count INT,
    message TEXT,
    completion_status VARCHAR(16),
    heartbeat_at TIMESTAMPTZ,
    error_category VARCHAR(64),
    error_summary TEXT,
    error_data_source VARCHAR(128),
    error_api VARCHAR(128),
    request_params_summary TEXT,
    upstream_error_code VARCHAR(128),
    upstream_error_message TEXT,
    error_occurred_at TIMESTAMPTZ,
    suspect_definition BOOLEAN NOT NULL DEFAULT FALSE,
    next_retry_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS uniq_admin_fetch_attempt_task_no
    ON alphafrog_admin_fetch_attempt(task_uuid, attempt_no);
CREATE INDEX IF NOT EXISTS idx_admin_fetch_attempt_job_uuid
    ON alphafrog_admin_fetch_attempt(job_uuid);
CREATE INDEX IF NOT EXISTS idx_admin_fetch_attempt_status_heartbeat
    ON alphafrog_admin_fetch_attempt(status, heartbeat_at);
CREATE INDEX IF NOT EXISTS idx_admin_fetch_attempt_next_retry
    ON alphafrog_admin_fetch_attempt(next_retry_at) WHERE next_retry_at IS NOT NULL;

-- 3. 历史数据回填：为每条还没有尝试记录的抓取任务补一条 attempt_no = 1 的尝试记录。
-- 重复执行时 WHERE NOT EXISTS 会跳过已有尝试的任务，ON CONFLICT 兜底并发或重复插入。
INSERT INTO alphafrog_admin_fetch_attempt (
    attempt_uuid,
    task_uuid,
    job_uuid,
    attempt_no,
    status,
    started_at,
    finished_at,
    fetched_items_count,
    message,
    completion_status,
    heartbeat_at,
    created_at,
    updated_at
)
SELECT
    gen_random_uuid()::text,
    t.task_uuid,
    t.job_uuid,
    1,
    t.status,
    CASE
        WHEN t.status IN ('RUNNING', 'SUCCESS', 'FAILURE', 'CANCELLED') THEN t.created_at
        ELSE NULL
    END,
    t.finished_at,
    t.fetched_items_count,
    t.message,
    CASE
        WHEN t.status = 'SUCCESS' THEN 'COMPLETE'
        WHEN t.status = 'CANCELLED' AND COALESCE(t.fetched_items_count, 0) > 0 THEN 'PARTIAL'
        ELSE 'NONE'
    END,
    NULL,
    t.created_at,
    COALESCE(t.updated_at, t.created_at)
FROM alphafrog_admin_fetch_task t
WHERE NOT EXISTS (
    SELECT 1
    FROM alphafrog_admin_fetch_attempt a
    WHERE a.task_uuid = t.task_uuid
)
ON CONFLICT (task_uuid, attempt_no) DO NOTHING;

-- 4. 新增任务事件表 alphafrog_admin_fetch_task_event：记录派发、开始、取消、失败等时间线事件。
-- 注意：job_uuid 允许为 NULL，用于兼容旧版 v1 单任务（不归属任何批次）产生的事件。
CREATE TABLE IF NOT EXISTS alphafrog_admin_fetch_task_event (
    id BIGSERIAL PRIMARY KEY,
    event_id VARCHAR(64) NOT NULL UNIQUE,
    job_uuid VARCHAR(64),
    task_uuid VARCHAR(64),
    attempt_no INT,
    event_type VARCHAR(64) NOT NULL,
    payload JSONB,
    actor VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_admin_fetch_task_event_job_created
    ON alphafrog_admin_fetch_task_event(job_uuid, created_at);
CREATE INDEX IF NOT EXISTS idx_admin_fetch_task_event_task_created
    ON alphafrog_admin_fetch_task_event(task_uuid, created_at);
