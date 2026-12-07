-- 此前改造：容量记录按泳道分开，容量判定改为单条原子语句。
--
-- 1. 两张调度状态表的作用域键从 32 字符放宽到 128 字符：
--    泳道标签最长 96 字符，「LANE:」前缀加最长标签是 101 字符。
-- 2. 容量表增加 last_flip 列，只服务「这一次判定是否翻转」的日志字段，
--    由判定语句在同一条语句里计算并通过 RETURNING 返回，每次判定覆盖。
-- 3. 不重置现有 GLOBAL 行，轮次表的两行种子保持不变。
--
-- 本脚本不写事务控制语句：迁移执行器 migrate/migrate.py 的
-- execute_sql_migration 用 autocommit=False 的连接把整份文件交给一次
-- cur.execute，接着在同一个事务里写 schema_migrations 台账行，最后才提交。
-- 脚本自己开启或提交事务会让表结构改动先提交、台账行落在另一个事务里，
-- 进程若恰好在两者之间退出，重跑时 ADD COLUMN 会报「列已存在」，
-- 执行器的 rollback 也回滚不了已提交的部分。

ALTER TABLE alphafrog_agent_scheduler_capacity_state
    ALTER COLUMN scope_key TYPE VARCHAR(128);

ALTER TABLE alphafrog_agent_scheduler_round
    ALTER COLUMN scope_key TYPE VARCHAR(128);

ALTER TABLE alphafrog_agent_scheduler_capacity_state
    ADD COLUMN last_flip BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN alphafrog_agent_scheduler_capacity_state.last_flip IS
    '最近一次判定的翻转标记，只服务日志与指标；每次判定由同一条语句覆盖，不参与判定。';
COMMENT ON COLUMN alphafrog_agent_scheduler_capacity_state.scope_key IS
    '作用域：GLOBAL 表示主环境（进程泳道为空）；LANE:<泳道标签> 表示测试泳道。';
