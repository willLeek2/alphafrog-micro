-- 平台 05：业务角色配置 schema 增加统一入口板块与写权限字段。
-- agent-role-capabilities 根对象 additionalProperties=false，角色模板 properties 也要声明新字段，
-- 否则配置中心保存带 adminConsoleSections / allowAdminWrite 的内容会被 JSON Schema 拒绝。
--
-- 由 migrate.py 扫描 v1.7 目录后自动执行。迁移管理器把整份文件包在一个事务里提交。
-- 手工回退用 rollbacks/v1.7/042_admin_console_role_capabilities_down.sql。
-- 可重复执行：字段已存在时 WHERE 条件不命中，不改任何行。

UPDATE alphafrog_config_type
SET schema_json = jsonb_set(
        schema_json::jsonb,
        '{properties,roles,additionalProperties,properties,adminConsoleSections}',
        '{"type": "array", "items": {"type": "string", "enum": ["run_trace", "fetch_task", "cost_audit", "ops_overview"]}}'::jsonb,
        true
    )::jsonb
WHERE name = 'agent-role-capabilities'
  AND NOT (schema_json::jsonb #> '{properties,roles,additionalProperties,properties}') ? 'adminConsoleSections';

UPDATE alphafrog_config_type
SET schema_json = jsonb_set(
        schema_json::jsonb,
        '{properties,roles,additionalProperties,properties,allowAdminWrite}',
        '{"type": "boolean"}'::jsonb,
        true
    )::jsonb
WHERE name = 'agent-role-capabilities'
  AND NOT (schema_json::jsonb #> '{properties,roles,additionalProperties,properties}') ? 'allowAdminWrite';
