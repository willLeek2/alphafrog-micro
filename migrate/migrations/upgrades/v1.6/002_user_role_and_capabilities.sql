-- 账号业务角色、单账号权限覆盖，以及按提问轮次统计单个工具调用次数。
-- 旧字段 user_level 继续原样返回，不再参与新版本权限计算。

ALTER TABLE alphafrog_user
    ADD COLUMN IF NOT EXISTS role_key VARCHAR(64) NOT NULL DEFAULT 'general_research';

ALTER TABLE alphafrog_user
    ADD COLUMN IF NOT EXISTS permission_overrides_json JSONB NOT NULL DEFAULT '{}'::jsonb;

UPDATE alphafrog_user
SET role_key = 'internal_admin'
WHERE user_type = 1127
  AND (role_key IS NULL OR role_key = 'general_research');

CREATE INDEX IF NOT EXISTS idx_user_role_key ON alphafrog_user(role_key);

COMMENT ON COLUMN alphafrog_user.role_key IS '业务角色编码，默认综合投研 general_research';
COMMENT ON COLUMN alphafrog_user.permission_overrides_json IS '单账号权限覆盖，优先级高于角色默认值';

CREATE TABLE IF NOT EXISTS alphafrog_agent_run_tool_call_budget (
    root_run_id VARCHAR(64) NOT NULL REFERENCES alphafrog_agent_run(id) ON DELETE CASCADE,
    turn_generation INTEGER NOT NULL CHECK (turn_generation >= 1),
    tool_name VARCHAR(128) NOT NULL,
    used_count BIGINT NOT NULL DEFAULT 0 CHECK (used_count >= 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (root_run_id, turn_generation, tool_name)
);

CREATE TABLE IF NOT EXISTS alphafrog_agent_run_tool_call_budget_operation (
    operation_id VARCHAR(512) PRIMARY KEY,
    root_run_id VARCHAR(64) NOT NULL REFERENCES alphafrog_agent_run(id) ON DELETE CASCADE,
    turn_generation INTEGER NOT NULL,
    tool_name VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_agent_run_tool_call_budget_root
    ON alphafrog_agent_run_tool_call_budget(root_run_id, turn_generation);

INSERT INTO alphafrog_config_type (name, data_id, config_group, service_name, schema_json, description)
VALUES (
    'agent-role-capabilities',
    'agent-role-capabilities.json',
    'alphafrog-config',
    'agent-service',
    '{
        "$schema": "http://json-schema.org/draft-07/schema#",
        "type": "object",
        "additionalProperties": false,
        "required": ["formatVersion", "defaultToolCallBudget", "globalToolCallBudgets", "roles"],
        "properties": {
            "formatVersion": {"type": "integer", "enum": [1]},
            "defaultToolCallBudget": {"type": "integer", "minimum": 0},
            "globalToolCallBudgets": {
                "type": "object",
                "additionalProperties": {"type": "integer", "minimum": 0}
            },
            "testCaptureLlmUserIds": {
                "type": "array",
                "items": {"type": "string"}
            },
            "testCaptureLlmLaneIds": {
                "type": "array",
                "items": {"type": "string"}
            },
            "roles": {
                "type": "object",
                "additionalProperties": {
                    "type": "object",
                    "properties": {
                        "displayName": {"type": "string"},
                        "observabilityTier": {"type": "string", "enum": ["basic", "standard", "extended", "admin"]},
                        "toolCallBudgets": {
                            "type": "object",
                            "additionalProperties": {"type": "integer", "minimum": 0}
                        },
                        "deniedTools": {
                            "type": "array",
                            "items": {"type": "string"}
                        },
                        "allowedModelTiers": {
                            "type": "array",
                            "items": {"type": "string"}
                        },
                        "allowedSearchSources": {
                            "type": "array",
                            "items": {"type": "string"}
                        },
                        "allowStageConfigOverride": {"type": "boolean"},
                        "allowDebugMode": {"type": "boolean"},
                        "allowCaptureLlmRequests": {"type": "boolean"},
                        "allowPlannerCandidateCount": {"type": "boolean"},
                        "allowContextOverride": {"type": "boolean"},
                        "allowCustomProvider": {"type": "boolean"},
                        "allowAdminDiagnostics": {"type": "boolean"}
                    }
                }
            }
        }
    }',
    '业务角色、全局单工具调用上限与测试期原始报文留存名单'
)
ON CONFLICT (name) DO UPDATE SET
    data_id = EXCLUDED.data_id,
    config_group = EXCLUDED.config_group,
    service_name = EXCLUDED.service_name,
    schema_json = EXCLUDED.schema_json,
    description = EXCLUDED.description;
