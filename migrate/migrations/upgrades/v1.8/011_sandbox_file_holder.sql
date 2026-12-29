-- 平台 01 子项 A：沙箱文件占用租约表。
-- 文件写/替换/删除接口通过 holder_task_id 与沙箱任务互斥，本表记录每次文件操作的租约与过期时间，
-- 到期后由过期清理任务释放对应占用槽并唤醒延后任务。

CREATE TABLE IF NOT EXISTS alphafrog_sandbox_file_holder (
  holder_id uuid PRIMARY KEY,
  workspace_id uuid NOT NULL,
  expires_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_sandbox_file_holder_workspace
  ON alphafrog_sandbox_file_holder (workspace_id);
