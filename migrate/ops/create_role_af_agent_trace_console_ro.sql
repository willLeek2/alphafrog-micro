-- 为统一后台运行轨迹只读查询创建专用登录角色。
-- 本文件不进入自动迁移序列，生产由运维在归档表创建后单独执行；口令不写在本脚本里。
-- 执行前由运维通过秘密配置流程设置口令，再用 ALTER ROLE ... PASSWORD 单独设置。
-- CREATE ROLE 通过 pg_roles 检查保证可重复执行；其余权限语句也可以重复执行。

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'af_agent_trace_console_ro') THEN
    CREATE ROLE af_agent_trace_console_ro
      LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS;
  END IF;
END
$$;

ALTER ROLE af_agent_trace_console_ro
  LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS;
ALTER ROLE af_agent_trace_console_ro SET default_transaction_read_only = on;
REVOKE ALL ON SCHEMA public FROM af_agent_trace_console_ro;
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM af_agent_trace_console_ro;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM af_agent_trace_console_ro;
GRANT USAGE ON SCHEMA public TO af_agent_trace_console_ro;
GRANT SELECT ON alphafrog_agent_run TO af_agent_trace_console_ro;
GRANT SELECT ON alphafrog_agent_run_trace_event TO af_agent_trace_console_ro;
GRANT SELECT ON alphafrog_agent_run_trace_detail TO af_agent_trace_console_ro;
