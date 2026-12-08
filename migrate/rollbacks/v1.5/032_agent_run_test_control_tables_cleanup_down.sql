-- 本次改造 032 的下行重建空表脚本：把被删除的 7 张测试控制表按原结构重建为空表。
--
-- 使用方式：停服务，用 psql 执行本脚本（整份在一个事务里）：
--     psql -v ON_ERROR_STOP=1 -f 032_agent_run_test_control_tables_cleanup_down.sql
-- 必须带 ON_ERROR_STOP=1：不带它时，某条语句出错后 psql 不会停下来，退出码仍然是 0；
-- 而事务里出过错以后 COMMIT 会被当成回滚执行，不看输出会误以为重建成功。
-- 本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 只重建结构，不恢复数据：032 执行前归档的记录需要时另行导入。
-- 建表语句不带 IF NOT EXISTS：某张表还在就说明 032 没有执行完，这里直接报错，不悄悄跳过。
--
-- 分两次交付（两阶段演练）：
--   第一次：本脚本重建空表，并在同一个事务里删掉 032 的台账行；库回到「032 还没执行」的状态。
--   第二次：按正常迁移流程再执行一次 032，确认删除脚本可以重复走通，演练到此结束。
-- 台账行必须和建表在同一个事务里删除：只重建表不删台账，迁移工具会认为 032 已执行，
-- 第二次执行就永远不会发生；只删台账不重建表，032 重跑时会因为表不存在而失败。
-- schema_migrations 可能不存在（从未用过迁移工具的库）：用 to_regclass 判一下，不存在就跳过，
-- 不在这里替操作者创建迁移工具的表。
--
-- 结构来源：005 建故障注入表，006 补 traffic_scope_id 非空列与 idx_agent_tool_job_fault_control_identity
-- 索引；014 建验收控制记录表；015 建放行点表；016 建认领表与场景结论表；017 建策略快照表与
-- 命中记录表，并给场景结论表补 5 个 policy_* 列。列、约束、索引与序列名都按原脚本；
-- 说明文字按现行用词改写。重建后再执行一次 032 即完成二次删除演练。

BEGIN;

-- 1. 故障注入表（005 + 006）。lane_id 实际保存部署标识；traffic_scope_id 是控制器计算的泳道标签。
CREATE TABLE alphafrog_agent_tool_job_fault_injection (
    id BIGSERIAL PRIMARY KEY,
    lane_id VARCHAR(128) NOT NULL,
    run_id VARCHAR(64) NOT NULL REFERENCES alphafrog_agent_run(id) ON DELETE CASCADE,
    scenario_id VARCHAR(128) NOT NULL,
    checkpoint VARCHAR(64) NOT NULL,
    action VARCHAR(32) NOT NULL,
    deployment_version VARCHAR(128) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    expires_at TIMESTAMPTZ NOT NULL,
    enabled_at TIMESTAMPTZ,
    consumed_at TIMESTAMPTZ,
    triggered_at TIMESTAMPTZ,
    restart_observed_at TIMESTAMPTZ,
    trigger_instance VARCHAR(256),
    traffic_scope_id VARCHAR(96) NOT NULL,
    CONSTRAINT alphafrog_agent_tool_job_fault_identity_key
        UNIQUE (lane_id, deployment_version, run_id, scenario_id, checkpoint),
    CONSTRAINT alphafrog_agent_tool_job_fault_checkpoint_check
        CHECK (checkpoint IN ('BEFORE_SANDBOX_SUBMIT', 'AFTER_SANDBOX_ACCEPTED',
                              'AFTER_RESUME_COMMITTED', 'AFTER_MODEL_COMPLETED')),
    CONSTRAINT alphafrog_agent_tool_job_fault_action_check
        CHECK (action IN ('THREAD_INTERRUPT', 'PROCESS_HALT')),
    CONSTRAINT alphafrog_agent_tool_job_fault_consumption_check
        CHECK ((consumed_at IS NULL AND triggered_at IS NULL)
            OR (consumed_at IS NOT NULL AND triggered_at IS NOT NULL)),
    CONSTRAINT alphafrog_agent_tool_job_fault_enablement_check
        CHECK ((enabled = FALSE AND enabled_at IS NULL)
            OR (enabled = TRUE AND enabled_at IS NOT NULL))
);

CREATE INDEX idx_agent_tool_job_fault_pending
    ON alphafrog_agent_tool_job_fault_injection(
        lane_id, deployment_version, run_id, checkpoint, expires_at)
    WHERE enabled = TRUE AND consumed_at IS NULL;

CREATE INDEX idx_agent_tool_job_fault_control_identity
    ON alphafrog_agent_tool_job_fault_injection(
        lane_id, traffic_scope_id, deployment_version, run_id, scenario_id);

COMMENT ON TABLE alphafrog_agent_tool_job_fault_injection IS
    '长工具恢复验收的受限一次性故障点；先原子消费，再中断线程或进程。';
COMMENT ON COLUMN alphafrog_agent_tool_job_fault_injection.lane_id IS
    'Agent 消费侧使用的 deployment_id；历史列名为 lane_id，暂时保留以兼容已发布代码。';
COMMENT ON COLUMN alphafrog_agent_tool_job_fault_injection.traffic_scope_id IS
    'Beta 控制器从部署状态计算的隔离泳道标签，用于阻止跨泳道写入和查询。';

-- 2. 验收控制记录表（014）：按泳道与部署代际提供冻结计划、冻结模型回合与结果放行策略。
CREATE TABLE alphafrog_agent_run_acceptance_fixture (
    id BIGSERIAL PRIMARY KEY,
    fixture_id VARCHAR(128) NOT NULL,
    lane_id VARCHAR(128) NOT NULL,
    traffic_scope_id VARCHAR(96) NOT NULL,
    deployment_version VARCHAR(128) NOT NULL,
    scenario_id VARCHAR(128) NOT NULL,
    plan_json JSONB,
    model_script_json JSONB NOT NULL,
    dispatch_policy_json JSONB,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    enabled_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    use_count BIGINT NOT NULL DEFAULT 0,
    last_used_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_identity_key
        UNIQUE (lane_id, deployment_version, fixture_id),
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_enablement_check
        CHECK ((enabled = FALSE AND enabled_at IS NULL)
            OR (enabled = TRUE AND enabled_at IS NOT NULL)),
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_use_check
        CHECK ((use_count = 0 AND last_used_at IS NULL)
            OR (use_count > 0 AND last_used_at IS NOT NULL))
);

CREATE INDEX idx_agent_run_acceptance_fixture_ready
    ON alphafrog_agent_run_acceptance_fixture(
        lane_id, deployment_version, fixture_id, expires_at)
    WHERE enabled = TRUE;

COMMENT ON TABLE alphafrog_agent_run_acceptance_fixture IS
    '阶段三验收的受限固定场景记录：按泳道与部署代际提供冻结计划、冻结模型回合与结果放行策略。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture.fixture_id IS
    '验收请求上下文里的 acceptanceFixtureId：请求只带编号，内容全部由受限控制面写入。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture.plan_json IS
    '冻结计划；写计划时必须带 executionMode，Agent 侧拿它与请求的执行模式比对，不符即拒绝创建。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture.model_script_json IS
    '冻结的模型回合，按顺序消费；工具调用的身份与原始顺序都在这里面。一个回合里 text 与 toolCalls 至少写一个，两个都写也可以。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture.dispatch_policy_json IS
    '结果放行与故障策略：延迟哪些成员、按什么顺序放行、哪些成员失败、注入哪种坏记录。';

-- 3. 放行点表（015）：被策略压住的成员结果，等放行点标成已放行才收尾。
CREATE TABLE alphafrog_agent_run_release_point (
    id BIGSERIAL PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL REFERENCES alphafrog_agent_run(id) ON DELETE CASCADE,
    release_key VARCHAR(128) NOT NULL,
    lane_id VARCHAR(128) NOT NULL,
    deployment_version VARCHAR(128) NOT NULL,
    opened_at TIMESTAMPTZ,
    opened_by VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT alphafrog_agent_run_release_point_identity_key
        UNIQUE (run_id, release_key),
    CONSTRAINT alphafrog_agent_run_release_point_open_check
        CHECK ((opened_at IS NULL AND opened_by IS NULL)
            OR (opened_at IS NOT NULL AND opened_by IS NOT NULL))
);

CREATE INDEX idx_agent_run_release_point_opened
    ON alphafrog_agent_run_release_point(run_id, release_key)
    WHERE opened_at IS NOT NULL;

COMMENT ON TABLE alphafrog_agent_run_release_point IS
    '阶段三验收固定场景的放行点：被策略压住的成员结果，等这里标成已放行才收尾。';
COMMENT ON COLUMN alphafrog_agent_run_release_point.release_key IS
    '放行策略里点名的放行点名字（holdUntilPoint 的值）。';
COMMENT ON COLUMN alphafrog_agent_run_release_point.opened_at IS
    '放行时刻；为空表示还没放行，被压住的成员继续等。';
COMMENT ON COLUMN alphafrog_agent_run_release_point.opened_by IS
    '放行动作是谁做的（控制面标识）；与放行时刻成对。';

-- 4. 模型回合认领表（016）：调用身份对应一个脚本回合，跨进程重启仍是同一份事实。
CREATE TABLE alphafrog_agent_run_acceptance_fixture_call (
    id BIGSERIAL PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    fixture_id VARCHAR(128) NOT NULL,
    scenario_id VARCHAR(128) NOT NULL,
    call_identity TEXT NOT NULL,
    call_stage VARCHAR(32) NOT NULL,
    turn_index INT NOT NULL,
    script_digest VARCHAR(64) NOT NULL,
    declared_for TEXT NOT NULL,
    optional_turn BOOLEAN NOT NULL DEFAULT FALSE,
    claimed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_call_identity_key
        UNIQUE (run_id, call_identity),
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_call_turn_key
        UNIQUE (run_id, turn_index),
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_call_turn_check
        CHECK (turn_index >= 0)
);

CREATE INDEX idx_agent_run_acceptance_fixture_call_run
    ON alphafrog_agent_run_acceptance_fixture_call(run_id, turn_index);

COMMENT ON TABLE alphafrog_agent_run_acceptance_fixture_call IS
    '阶段三验收固定场景的模型回合认领表：调用身份对应脚本回合，跨进程重启仍然是同一份事实。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_call.call_identity IS
    '模型调用的稳定身份（阶段 + 域字段），同一段重做、重启后重领都是同一个值。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_call.script_digest IS
    '认领时那份脚本内容的 sha-256：内容被原位改过时重放会拒绝，避免一次验收说不清用的是哪一版。';

-- 5. 场景结论表（016 建表，017 补 5 个 policy_* 列）：声明快照与终态核对结论。
CREATE TABLE alphafrog_agent_run_acceptance_fixture_scenario (
    id BIGSERIAL PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    fixture_id VARCHAR(128) NOT NULL,
    scenario_id VARCHAR(128) NOT NULL,
    script_digest VARCHAR(64) NOT NULL,
    script_size INT NOT NULL,
    declarations_json JSONB NOT NULL,
    required_turn_count INT NOT NULL,
    optional_turn_count INT NOT NULL,
    verdict VARCHAR(32) NOT NULL DEFAULT 'pending',
    claimed_turn_count INT,
    required_missing_count INT,
    detail TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    recorded_at TIMESTAMPTZ,
    policy_rule_count INT,
    policy_hit_rule_count INT,
    policy_missing_count INT,
    policy_unapplied_count INT,
    policy_detail TEXT,
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_scenario_run_key
        UNIQUE (run_id),
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_scenario_verdict_check
        CHECK (verdict IN ('pending', 'complete', 'script_incomplete'))
);

CREATE INDEX idx_agent_run_acceptance_fixture_scenario_verdict
    ON alphafrog_agent_run_acceptance_fixture_scenario(verdict, created_at);

COMMENT ON TABLE alphafrog_agent_run_acceptance_fixture_scenario IS
    '固定场景运行用的场景声明快照与终态核对结论：脚本写了但实际没发生的必答回合要能被点名。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_scenario.declarations_json IS
    '脚本里全部回合的声明：验收结论里「这次到底要求发生哪些调用」读它，不再依赖控制记录还在不在。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_scenario.detail IS
    '没发生的必答声明清单（含回合序号与声明原文），以及核对没做（运行还没走到终态）时的说明。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_scenario.policy_rule_count IS
    '这次验收要求点名的规则条数（策略快照里的条数；没写策略时为空）。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_scenario.policy_hit_rule_count IS
    '真的打中过成员、并且被点名的动作真的落到这条成员身上的规则条数。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_scenario.policy_missing_count IS
    '一次都没打中任何成员的规则条数。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_scenario.policy_unapplied_count IS
    '打中了成员、但被点名的动作没有落到它身上的规则条数（例如点名的成员当场就出了结果，'
    '压住与等兄弟成员没有可等的东西）。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_scenario.policy_detail IS
    '没打中的规则清单与动作没有生效的规则清单（规则序号、动作、选择器写法）。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_scenario.verdict IS
    '终态核对结论：complete 要求发生的事都发生了、点名的动作也都生效了；script_incomplete 有必答回复'
    '没发生、点名的规则一条都没打中、或者点名的动作没有生效；pending 还没走到终态。';

-- 6. 策略快照表（017）：读到策略时的规则清单。
CREATE TABLE alphafrog_agent_run_acceptance_fixture_policy (
    id BIGSERIAL PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    fixture_id VARCHAR(128) NOT NULL,
    scenario_id VARCHAR(128) NOT NULL,
    policy_digest VARCHAR(64) NOT NULL,
    rules_json JSONB NOT NULL,
    rule_count INT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_policy_run_key UNIQUE (run_id)
);

COMMENT ON TABLE alphafrog_agent_run_acceptance_fixture_policy IS
    '固定场景运行读到时的那份放行策略：验收结论里「这次点名要求哪些调用」读它，不再依赖控制记录还在不在。';

-- 7. 规则命中记录表（017）：每条规则打中了哪一条成员、动作有没有真的落到它身上。
CREATE TABLE alphafrog_agent_run_acceptance_fixture_rule_hit (
    id BIGSERIAL PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    rule_index INT NOT NULL,
    selector_text TEXT NOT NULL,
    action VARCHAR(32) NOT NULL,
    group_id BIGINT NOT NULL,
    plan_generation INT NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    node_attempt INT NOT NULL,
    segment_sequence INT NOT NULL,
    model_turn INT NOT NULL,
    member_seq INT NOT NULL,
    tool_call_id VARCHAR(128),
    matched_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    action_settled_at TIMESTAMPTZ,
    action_outcome VARCHAR(32),
    action_detail TEXT,
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_rule_hit_key
        UNIQUE (run_id, rule_index),
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_rule_hit_index_check
        CHECK (rule_index >= 0),
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_rule_hit_outcome_check
        CHECK (action_outcome IS NULL OR action_outcome IN
            ('hold_waiting', 'peer_waiting', 'designated_failure', 'not_applied')),
    CONSTRAINT alphafrog_agent_run_acceptance_fixture_rule_hit_settled_check
        CHECK ((action_settled_at IS NULL) = (action_outcome IS NULL))
);

CREATE INDEX idx_agent_run_acceptance_fixture_rule_hit_run
    ON alphafrog_agent_run_acceptance_fixture_rule_hit(run_id, rule_index);

COMMENT ON TABLE alphafrog_agent_run_acceptance_fixture_rule_hit IS
    '放行策略里每条规则打中了哪一条成员、以及被点名的动作有没有真的落到它身上：一条都没打中、'
    '或者动作没生效的规则要在终态结论里被点名。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_rule_hit.selector_text IS
    '规则选择器的规范写法（字段名按字母序）：规则写错字段名时会一条都不打中，核对结论按它点名。';
COMMENT ON COLUMN alphafrog_agent_run_acceptance_fixture_rule_hit.action_outcome IS
    '动作真的落到点名成员身上时的结果：hold_waiting（压住等放行点）、peer_waiting（等兄弟成员先落终态）、'
    'designated_failure（按失败收尾）；not_applied 表示点名了成员但动作没有生效。';

-- 8. 删掉 032 的迁移台账行，让第二次交付可以重新执行 032。
--    文件名精确匹配，避免误删别的模块同号迁移；迁移工具不存在时跳过。
DO $$
BEGIN
    IF to_regclass('schema_migrations') IS NOT NULL THEN
        DELETE FROM schema_migrations
        WHERE version = '032'
          AND filename = '032_agent_run_test_control_tables_cleanup.sql'
          AND migration_type = 'sql';
    END IF;
END
$$;

COMMIT;
