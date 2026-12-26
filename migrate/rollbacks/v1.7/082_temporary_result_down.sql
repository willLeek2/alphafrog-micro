-- 回退 082_temporary_result.sql。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。
-- DROP TABLE 会删掉未保存的临时结果，不可恢复。

BEGIN;

DROP TABLE IF EXISTS alphafrog_temporary_result;

COMMIT;
