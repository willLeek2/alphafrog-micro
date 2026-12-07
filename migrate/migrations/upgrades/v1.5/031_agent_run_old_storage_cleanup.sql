-- 本次改造：下线第一版业务存储与运行表锚点列。
--
-- 1. 删除等待成员停机表与等待成员表。停机表先删，避免它的外键挡住成员表。
-- 2. 删除子运行意图表指向旧等待成员表的外键。026 回退演练可能把它补回来，这里先防御性移除；
--    031 之后意图表继续保留，作为子运行内联改造内联创建的幂等账本。
-- 3. 删除子运行投递表。子运行内联改造之后新路径不再写投递行，029 已把意图创建改为内联，031 只清理旧队列。
-- 4. 删除运行表 tool_job_anchor_json 列。第二版的等待组、任务表与租约接管已承接它的职责；
--    运行表同名的 dag_node 列不属于本步，保持不动。
-- 5. 删除意图表 parent_deployment_generation_id 列。部署代际判断随第一版一起退出。
-- 6. 运行表与工作项表的 scheduler_version 默认值改为 DUAL_POOL_V2。历史行与 CHECK 约束保留。
--
-- 本脚本不写事务控制语句：迁移执行器把整份文件交给一次 cur.execute，再在同一个事务里写台账行，
-- 脚本自己提交会让表结构改动与台账行分属两个事务，重跑时删表会报「表不存在」。
-- 本脚本不设下行重建：回退方式是还原对应提交并部署上一版。

ALTER TABLE alphafrog_agent_run_child_intent
    DROP CONSTRAINT IF EXISTS agent_run_child_intent_member_fk;

DROP TABLE IF EXISTS alphafrog_agent_run_wait_member_stop;
DROP TABLE IF EXISTS alphafrog_agent_run_wait_member;
DROP TABLE IF EXISTS alphafrog_agent_run_child_outbox;

ALTER TABLE alphafrog_agent_run
    DROP COLUMN IF EXISTS tool_job_anchor_json;

ALTER TABLE alphafrog_agent_run_child_intent
    DROP COLUMN IF EXISTS parent_deployment_generation_id;

ALTER TABLE alphafrog_agent_run
    ALTER COLUMN scheduler_version SET DEFAULT 'DUAL_POOL_V2';

ALTER TABLE alphafrog_agent_run_work_item
    ALTER COLUMN scheduler_version SET DEFAULT 'DUAL_POOL_V2';
