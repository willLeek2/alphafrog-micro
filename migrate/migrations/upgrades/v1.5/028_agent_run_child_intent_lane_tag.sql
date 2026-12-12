-- 子运行意图表补父泳道列：意图行按父运行创建时的泳道冻结，供跨泳道归属校验。
--
-- 列可空，空值表示主 Beta 泳道，与运行表 lane_tag 的约定一致，不加非空约束。
-- 存量行按父运行的 lane_tag 回填；父运行已被删除的孤儿意图行回填不到，保持空值，
-- 这类行没有可归属的父运行，仍按原有收尾逻辑处理。
-- 回退脚本只删除本列：父部署代际列继续写入，上一版程序仍按代际比对。
ALTER TABLE alphafrog_agent_run_child_intent
    ADD COLUMN IF NOT EXISTS parent_lane_tag VARCHAR(96);

UPDATE alphafrog_agent_run_child_intent i
   SET parent_lane_tag = r.lane_tag
  FROM alphafrog_agent_run r
 WHERE r.id = i.parent_run_id
   AND i.parent_lane_tag IS DISTINCT FROM r.lane_tag;

COMMENT ON COLUMN alphafrog_agent_run_child_intent.parent_lane_tag IS
    '父运行创建时的泳道标签；空值表示主泳道，与运行表 lane_tag 同口径。';
