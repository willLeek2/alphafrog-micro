-- 业务角色配置增加知识库来源字段 allowedRetrievalSources。
-- 002 的角色配置 schema 只声明了 allowedSearchSources 且 additionalProperties=false，
-- 不补这个字段时配置中心写入 allowedRetrievalSources 会被 JSON Schema 校验拒绝。

UPDATE alphafrog_config_type
SET schema_json = jsonb_set(
        schema_json::jsonb,
        '{properties,roles,additionalProperties,properties,allowedRetrievalSources}',
        '{"type": "array", "items": {"type": "string"}}'::jsonb,
        true
    )::jsonb
WHERE name = 'agent-role-capabilities'
  AND NOT (schema_json::jsonb #> '{properties,roles,additionalProperties,properties}') ? 'allowedRetrievalSources';
