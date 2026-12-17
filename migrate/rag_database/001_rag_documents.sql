-- ============================================================================
-- 独立知识库 alphafrog_rag 初始化脚本
--
-- 1. 本文件初始化的是独立知识库 alphafrog_rag，它和业务主库 alphafrog 是两个
--    独立的数据库，下面两张表都建在独立存储服务器的知识库里。
-- 2. 本脚本由运维在独立存储服务器初始化数据库时手工执行。现有迁移工具
--    migrate/migrate.py 只面向业务主库（读取 .env 的 AF_DB_MAIN_* 一套变量或
--    migrate_config.yml 的一套连接），并且只枚举 migrations/upgrades/ 下的版本
--    目录，不会执行本文件所在的 migrate/rag_database/ 目录。
-- 3. 时间列含义：ann_date（公告披露日）、trade_date（研报发布日）存的是
--    北京时间（Asia/Shanghai）当天零点的 13 位毫秒整数时间戳，
--    例如 2026-12-16 00:00:00（Asia/Shanghai）存为 1797350400000。
--
-- 本文件全部语句带 IF NOT EXISTS，可重复执行，不含 ALTER、不含 DROP。
-- ============================================================================

-- 上市公司公告元数据表（存摘要级别，不含PDF全文）
CREATE TABLE IF NOT EXISTS alphafrog_rag_announcement (
    id              BIGSERIAL PRIMARY KEY,
    ts_code         VARCHAR(20)  NOT NULL,
    company_name    VARCHAR(100),
    ann_date        BIGINT       NOT NULL,  -- 北京时间零点的 13 位毫秒整数（Asia/Shanghai 00:00:00）
    title           TEXT         NOT NULL,
    url             TEXT,                   -- TuShare 返回的原始 PDF 链接（仅用于下载，ingestion 后不再使用）
    rec_time        VARCHAR(30),            -- 发布时间字符串
    oss_url         TEXT,                   -- 本机 ingestion 脚本上传后的阿里云 OSS 全文 URL（Markdown）
    vectorized      BOOLEAN DEFAULT FALSE,  -- 是否已写入 Qdrant
    created_at      TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (ts_code, ann_date, title)
);

CREATE INDEX IF NOT EXISTS idx_rag_ann_date ON alphafrog_rag_announcement(ann_date);
CREATE INDEX IF NOT EXISTS idx_rag_ann_ts_code ON alphafrog_rag_announcement(ts_code);
CREATE INDEX IF NOT EXISTS idx_rag_ann_vectorized ON alphafrog_rag_announcement(vectorized) WHERE vectorized = FALSE;

-- 券商研究报告元数据表
CREATE TABLE IF NOT EXISTS alphafrog_rag_research_report (
    id              BIGSERIAL PRIMARY KEY,
    trade_date      BIGINT       NOT NULL,  -- 北京时间零点的 13 位毫秒整数（Asia/Shanghai 00:00:00）
    title           TEXT         NOT NULL,
    abstr           TEXT,                   -- 研报摘要（TuShare直接返回，可直接向量化）
    report_type     VARCHAR(20),            -- 个股研报 / 行业研报
    author          VARCHAR(200),
    stock_name      VARCHAR(100),
    ts_code         VARCHAR(20),
    inst_csname     VARCHAR(100),           -- 机构/券商名称
    ind_name        VARCHAR(100),           -- 行业名称
    url             TEXT,                   -- TuShare 返回的原始 PDF 链接（仅用于下载）
    oss_url         TEXT,                   -- 本机 ingestion 后的阿里云 OSS 全文 URL（Markdown 或摘要纯文本）
    vectorized      BOOLEAN DEFAULT FALSE,
    created_at      TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (trade_date, title, inst_csname)
);

CREATE INDEX IF NOT EXISTS idx_rag_report_date ON alphafrog_rag_research_report(trade_date);
CREATE INDEX IF NOT EXISTS idx_rag_report_ind ON alphafrog_rag_research_report(ind_name);
CREATE INDEX IF NOT EXISTS idx_rag_report_vectorized ON alphafrog_rag_research_report(vectorized) WHERE vectorized = FALSE;
