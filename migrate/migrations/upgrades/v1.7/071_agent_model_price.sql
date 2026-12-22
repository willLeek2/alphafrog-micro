-- 模型单价表：按模型名与生效时间追加版本，已有行不允许修改或删除。
-- 本脚本只建表结构和禁止改删的触发器，不写入业务单价。
--
-- 本脚本全部语句幂等（IF NOT EXISTS / CREATE OR REPLACE），重复执行不报错、不产生重复结构。
-- 不写事务控制语句：迁移执行器把整份文件交给一次执行，由执行器统一提交或回退。
-- 手工回退用 rollbacks/v1.7/071_agent_model_price_down.sql。

CREATE TABLE IF NOT EXISTS alphafrog_agent_model_price (
    id BIGSERIAL PRIMARY KEY,
    model_name VARCHAR(160) NOT NULL,
    endpoint_name VARCHAR(64),
    price_version VARCHAR(64) NOT NULL,
    effective_from TIMESTAMPTZ NOT NULL,
    input_unit_price NUMERIC(20,8) NOT NULL,
    output_unit_price NUMERIC(20,8) NOT NULL,
    cached_input_unit_price NUMERIC(20,8),
    price_unit VARCHAR(32) NOT NULL,
    currency VARCHAR(8) NOT NULL DEFAULT 'USD',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(64),
    CONSTRAINT uq_agent_model_price_model_version UNIQUE (model_name, price_version),
    CONSTRAINT uq_agent_model_price_model_effective UNIQUE (model_name, effective_from),
    CONSTRAINT chk_agent_model_price_input_unit_price CHECK (input_unit_price >= 0),
    CONSTRAINT chk_agent_model_price_output_unit_price CHECK (output_unit_price >= 0),
    CONSTRAINT chk_agent_model_price_cached_input_unit_price CHECK (cached_input_unit_price >= 0)
);

-- 按模型取生效单价时按生效时间倒序读取最新一行。
CREATE INDEX IF NOT EXISTS idx_agent_model_price_model_effective
    ON alphafrog_agent_model_price (model_name, effective_from DESC);

COMMENT ON TABLE alphafrog_agent_model_price IS
    '模型单价：按模型名追加生效版本，已有行不允许修改或删除；本表由受控写入服务或手工 INSERT 录入，迁移脚本不写入业务单价。';
COMMENT ON COLUMN alphafrog_agent_model_price.id IS
    '自增主键。';
COMMENT ON COLUMN alphafrog_agent_model_price.model_name IS
    '模型名。';
COMMENT ON COLUMN alphafrog_agent_model_price.endpoint_name IS
    '入口名；本版按模型定价，先留空。';
COMMENT ON COLUMN alphafrog_agent_model_price.price_version IS
    '单价版本号，同一模型下一版一行；命名为 {yyyyMMdd}-{seq}。';
COMMENT ON COLUMN alphafrog_agent_model_price.effective_from IS
    '开始生效时间；匹配成本行时选取 effective_from 不晚于 called_at 的最新一行。';
COMMENT ON COLUMN alphafrog_agent_model_price.input_unit_price IS
    '输入词元单价。';
COMMENT ON COLUMN alphafrog_agent_model_price.output_unit_price IS
    '输出词元单价。';
COMMENT ON COLUMN alphafrog_agent_model_price.cached_input_unit_price IS
    '缓存输入词元单价。';
COMMENT ON COLUMN alphafrog_agent_model_price.price_unit IS
    '计价单位，本版为 PER_MILLION_TOKENS。';
COMMENT ON COLUMN alphafrog_agent_model_price.currency IS
    '币种，默认 USD。';
COMMENT ON COLUMN alphafrog_agent_model_price.created_at IS
    '入库时间。';
COMMENT ON COLUMN alphafrog_agent_model_price.created_by IS
    '写入服务入参；手工 SQL 写入时填 manual-sql。';

-- 业务路径改、删都会被拒绝。单价只允许插入新版本。
CREATE OR REPLACE FUNCTION alphafrog_agent_model_price_guard()
RETURNS trigger
LANGUAGE plpgsql
AS $price_guard$
BEGIN
    RAISE EXCEPTION 'alphafrog_agent_model_price is insert-only'
        USING ERRCODE = 'restrict_violation';
END;
$price_guard$;

DROP TRIGGER IF EXISTS trg_agent_model_price_no_update_delete
    ON alphafrog_agent_model_price;
CREATE TRIGGER trg_agent_model_price_no_update_delete
    BEFORE UPDATE OR DELETE ON alphafrog_agent_model_price
    FOR EACH ROW
    EXECUTE FUNCTION alphafrog_agent_model_price_guard();
