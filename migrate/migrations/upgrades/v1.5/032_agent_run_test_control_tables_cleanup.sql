-- 本次改造：下线 7 张测试控制表。
--
-- 这 7 张表只服务阶段三的验收控制记录（脚本模型、放行策略、人工扣留、故障强退注入）。
-- 验收能力已经迁到只在 beta-acceptance 构建里编译的 src/acceptance 目录，正式库不再需要这些表。
--
-- 1. alphafrog_agent_tool_job_fault_injection：005 建表，006 补 traffic_scope_id 列与控制身份索引。
-- 2. alphafrog_agent_run_acceptance_fixture：014 建表。
-- 3. alphafrog_agent_run_release_point：015 建表。
-- 4. alphafrog_agent_run_acceptance_fixture_call：016 建表。
-- 5. alphafrog_agent_run_acceptance_fixture_scenario：016 建表，017 补 5 个 policy_* 列。
-- 6. alphafrog_agent_run_acceptance_fixture_policy：017 建表。
-- 7. alphafrog_agent_run_acceptance_fixture_rule_hit：017 建表。
--
-- 执行条件：本次改造启用 beta-acceptance 的泳道验收完成后，由 Beta 负责人确认没有其他在途泳道
-- 依赖这些表，并先导出归档。没有别的表通过外键引用这 7 张表，删除顺序无关。
-- 下行重建空表脚本：migrate/rollbacks/v1.5/032_agent_run_test_control_tables_cleanup_down.sql。
--
-- 本脚本不写事务控制语句：迁移执行器把整份文件交给一次 cur.execute，再在同一个事务里写台账行，
-- 脚本自己提交会让表结构改动与台账行分属两个事务。

DROP TABLE IF EXISTS alphafrog_agent_tool_job_fault_injection;
DROP TABLE IF EXISTS alphafrog_agent_run_acceptance_fixture;
DROP TABLE IF EXISTS alphafrog_agent_run_release_point;
DROP TABLE IF EXISTS alphafrog_agent_run_acceptance_fixture_call;
DROP TABLE IF EXISTS alphafrog_agent_run_acceptance_fixture_scenario;
DROP TABLE IF EXISTS alphafrog_agent_run_acceptance_fixture_policy;
DROP TABLE IF EXISTS alphafrog_agent_run_acceptance_fixture_rule_hit;
