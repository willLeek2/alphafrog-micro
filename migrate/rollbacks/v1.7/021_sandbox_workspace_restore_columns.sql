ALTER TABLE alphafrog_sandbox_workspace
    DROP COLUMN IF EXISTS restore_in_progress;

ALTER TABLE alphafrog_sandbox_workspace
    DROP COLUMN IF EXISTS restored_version_id;
