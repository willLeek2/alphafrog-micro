-- 回退业务角色配置 schema 中的统一入口板块与写权限字段。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 042_admin_console_role_capabilities_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里。
-- 可重复执行：字段不存在时不会修改任何行。
-- 如果角色配置内容已经写入这两个字段，回退前应先把角色配置内容
-- 恢复到不含这两个字段的版本，否则该内容无法通过回退后的 JSON Schema 校验。

BEGIN;

UPDATE alphafrog_config_type
SET schema_json = (schema_json::jsonb #- '{properties,roles,additionalProperties,properties,adminConsoleSections}')::jsonb
WHERE name = 'agent-role-capabilities'
  AND (schema_json::jsonb #> '{properties,roles,additionalProperties,properties}') ? 'adminConsoleSections';

UPDATE alphafrog_config_type
SET schema_json = (schema_json::jsonb #- '{properties,roles,additionalProperties,properties,allowAdminWrite}')::jsonb
WHERE name = 'agent-role-capabilities'
  AND (schema_json::jsonb #> '{properties,roles,additionalProperties,properties}') ? 'allowAdminWrite';

COMMIT;
