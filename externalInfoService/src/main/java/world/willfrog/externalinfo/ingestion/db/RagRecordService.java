package world.willfrog.externalinfo.ingestion.db;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import world.willfrog.externalinfo.config.RagDataSourceConfiguration;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * RAG 待处理记录查询 + 状态更新服务。
 *
 * <p>对应 fetch_scripts/rag_ingestion/db_client.py 旧实现的 SQL 部分。
 * 旧实现直接 psycopg2 连库，本类把同样的 SQL 暴露为 HTTP 端点供 fetch_scripts 远程调用。</p>
 *
 * <p>本类读写知识库独立数据源（{@code ragJdbcTemplate}）：配置了
 * {@code alphafrog.datasource.rag.host} 时绑定独立连接池，否则沿用主库数据源。
 * {@code MarketNewsService} 等其余数据库访问仍走主库。</p>
 *
 * <p>与旧 DAO 的差异：
 * <ul>
 *   <li>domesticFetchService 旧 DAO 只暴露 findUnprocessed(limit)，没有日期/ts_code/title 过滤；
 *       本服务是 fetch_scripts 全量过滤能力的 server-side 镜像</li>
 *   <li>按指数成分股筛选（type=select 的 EXISTS 子查询）已移除：改由网关先调成分股接口
 *       展开成代码列表再传入，本服务收到 select 形态直接报错</li>
 *   <li>announcement / research_report 两张表走并列分支，避免运行时拼 SQL 字符串</li>
 * </ul>
 */
@Service
@Slf4j
public class RagRecordService {

    private static final String ANN_TABLE = "alphafrog_rag_announcement";
    private static final String REPORT_TABLE = "alphafrog_rag_research_report";

    private static final DateTimeFormatter YYYYMMDD = DateTimeFormatter.ofPattern("yyyyMMdd");

    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbcTemplate;

    public RagRecordService(
            @Qualifier(RagDataSourceConfiguration.RAG_JDBC_TEMPLATE_BEAN) JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ── 查询 ──────────────────────────────────────────────────

    /**
     * 查询待处理记录。返回 List<Map<String,Object>>，键名为 lowerCamelCase
     * （id / tsCode / annDate 或 tradeDate / title / url / abstr / ossUrl），
     * 与 records_json 的字段契约一致。
     */
    public List<Map<String, Object>> findUnprocessed(RagRecordListRequest req) {
        String docType = req.getDocType();
        if (docType == null || docType.isBlank()) {
            throw new IllegalArgumentException("docType is required");
        }
        int limit = req.getLimit() == null ? 50 : Math.max(0, req.getLimit());
        int offset = req.getOffset() == null ? 0 : Math.max(0, req.getOffset());

        SqlAndParams built = buildUnprocessedQuery(docType, req);
        String sql = built.sql + " ORDER BY d.id LIMIT ? OFFSET ?";
        List<Object> params = new ArrayList<>(built.params);
        params.add(limit);
        params.add(offset);

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, params.toArray());
        List<Map<String, Object>> records = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            records.add(toCamelKeyRecord(row));
        }
        log.info("[RagRecordService] findUnprocessed docType={} stage={} rows={} sql={}",
                docType, req.getStage(), records.size(), sql);
        return records;
    }

    // ── 对账查询 ───────────────────────────────────────────────

    /**
     * 按文档类型统计三个阶段的记录数，供知识库对账使用：
     * 待处理（vectorized = FALSE 且 oss_url IS NULL）、
     * 已上传未向量化（vectorized = FALSE 且 oss_url IS NOT NULL）、
     * 已向量化（vectorized = TRUE）。
     */
    public StageCounts countByStage(String docType) {
        String table = tableForDocType(docType);
        Long pending = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE vectorized = FALSE AND oss_url IS NULL",
                Long.class);
        Long uploaded = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE vectorized = FALSE AND oss_url IS NOT NULL",
                Long.class);
        Long vectorized = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE vectorized = TRUE",
                Long.class);
        return new StageCounts(docType,
                pending == null ? 0 : pending,
                uploaded == null ? 0 : uploaded,
                vectorized == null ? 0 : vectorized);
    }

    /** 已向量化记录的阶段计数。 */
    public record StageCounts(String docType, long pending, long uploadedNotVectorized, long vectorized) {
    }

    /**
     * 返回已向量化记录的 id 与 ossUrl（键名 lowerCamelCase），供知识库对账比对。
     */
    public List<Map<String, Object>> listVectorized(String docType) {
        String table = tableForDocType(docType);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT d.id, d.oss_url FROM " + table + " d WHERE d.vectorized = TRUE");
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(toCamelKeyRecord(row));
        }
        return result;
    }

    // ── 原文归属查询 ───────────────────────────────────────────

    /**
     * 按原文地址（oss_url）查找对应文档类型。
     *
     * <p>先查公告分表 alphafrog_rag_announcement，未命中再查研报分表
     * alphafrog_rag_research_report，均未命中返回空。</p>
     */
    public Optional<String> findDocTypeByOssUrl(String ossUrl) {
        if (ossUrl == null || ossUrl.isBlank()) {
            return Optional.empty();
        }
        String url = ossUrl.trim();
        if (existsByOssUrl(ANN_TABLE, url)) {
            return Optional.of("announcement");
        }
        if (existsByOssUrl(REPORT_TABLE, url)) {
            return Optional.of("research_report");
        }
        return Optional.empty();
    }

    private boolean existsByOssUrl(String table, String ossUrl) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT 1 FROM " + table + " WHERE oss_url = ? LIMIT 1",
                new Object[]{ossUrl});
        return rows != null && !rows.isEmpty();
    }

    // ── 更新 ──────────────────────────────────────────────────

    /** 写入 OSS object key。返回受影响行数（0/1）。 */
    public int markOssUploaded(RagRecordMarkRequest req) {
        String docType = requireDocType(req);
        if (req.getOssKey() == null || req.getOssKey().isBlank()) {
            throw new IllegalArgumentException("ossKey is required for mark-oss-uploaded");
        }
        if (req.getRecordId() == null) {
            throw new IllegalArgumentException("recordId is required");
        }
        String table = tableForDocType(docType);
        int n = jdbcTemplate.update(
                "UPDATE " + table + " SET oss_url = ? WHERE id = ?",
                req.getOssKey(), req.getRecordId());
        log.info("[RagRecordService] markOssUploaded docType={} recordId={} affected={}",
                docType, req.getRecordId(), n);
        return n;
    }

    /** 标记向量化完成。返回受影响行数（0/1）。 */
    public int markVectorized(RagRecordMarkRequest req) {
        String docType = requireDocType(req);
        if (req.getRecordId() == null) {
            throw new IllegalArgumentException("recordId is required");
        }
        String table = tableForDocType(docType);
        int n = jdbcTemplate.update(
                "UPDATE " + table + " SET vectorized = TRUE WHERE id = ?",
                req.getRecordId());
        log.info("[RagRecordService] markVectorized docType={} recordId={} affected={}",
                docType, req.getRecordId(), n);
        return n;
    }

    // ── 内部 ──────────────────────────────────────────────────

    private String requireDocType(RagRecordMarkRequest req) {
        String docType = req.getDocType();
        if (docType == null || docType.isBlank()) {
            throw new IllegalArgumentException("docType is required");
        }
        return docType;
    }

    private String tableForDocType(String docType) {
        if ("announcement".equals(docType)) return ANN_TABLE;
        if ("research_report".equals(docType)) return REPORT_TABLE;
        throw new IllegalArgumentException("unsupported docType: " + docType);
    }

    /** 拼装主 SQL：列选择 + WHERE 子句 + 参数。 */
    private SqlAndParams buildUnprocessedQuery(String docType, RagRecordListRequest req) {
        String table = tableForDocType(docType);
        // 公告: id, ts_code, ann_date, title, url, oss_url
        // 研报: id, ts_code, trade_date, title, abstr, url, oss_url
        String dateColumn = "announcement".equals(docType) ? "ann_date" : "trade_date";
        String select;
        if ("announcement".equals(docType)) {
            select = "SELECT d.id, d.ts_code, d.ann_date, d.title, d.url, d.oss_url ";
        } else {
            select = "SELECT d.id, d.ts_code, d.trade_date, d.title, d.abstr, d.url, d.oss_url ";
        }
        String fromClause = "FROM " + table + " d ";

        List<String> conditions = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        conditions.add("d.vectorized = FALSE");
        appendStageCondition(conditions, req.getStage());

        appendDateConditions(conditions, params, dateColumn, req.getDateFrom(), req.getDateTo());
        appendTsCodeConditions(conditions, params, req.getTsCode());
        appendTitleConditions(conditions, params, req.getTitlePatterns(), req.getTitleMatch());

        String where = "WHERE " + String.join(" AND ", conditions) + " ";
        return new SqlAndParams(select + fromClause + where, params);
    }

    /**
     * 按查询阶段生成 oss_url 条件：
     * 空或 pending 是"尚未上传原文"（oss_url IS NULL）；
     * uploaded 是"已上传原文但未完成向量化"（oss_url IS NOT NULL）；其他值报错。
     */
    private void appendStageCondition(List<String> conditions, String stage) {
        String normalized = stage == null ? "" : stage.trim();
        if (normalized.isEmpty() || "pending".equals(normalized)) {
            conditions.add("d.oss_url IS NULL");
            return;
        }
        if ("uploaded".equals(normalized)) {
            conditions.add("d.oss_url IS NOT NULL");
            return;
        }
        throw new IllegalArgumentException("stage 只支持 pending 或 uploaded, got: " + normalized);
    }

    private void appendDateConditions(List<String> conditions, List<Object> params,
                                      String dateColumn, String dateFrom, String dateTo) {
        if (dateFrom != null && !dateFrom.isBlank()) {
            conditions.add("d." + dateColumn + " >= ?");
            params.add(yyyymmddToMs(dateFrom));
        }
        if (dateTo != null && !dateTo.isBlank()) {
            // 含 dateTo 当天：用下一天午夜作为严格小于的上界
            conditions.add("d." + dateColumn + " < ?");
            params.add(yyyymmddToMs(dateTo) + 86_400_000L);
        }
    }

    private void appendTsCodeConditions(List<String> conditions, List<Object> params, Object raw) {
        if (raw == null) {
            return;
        }
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) return;
            conditions.add("d.ts_code = ?");
            params.add(s);
            return;
        }
        if (raw instanceof List) {
            List<?> list = (List<?>) raw;
            if (list.isEmpty()) {
                // list 但空 → fail closed: 不返回任何记录 (WHERE 1=0)
                conditions.add("1 = 0");
                return;
            }
            List<String> codes = new ArrayList<>();
            for (Object o : list) {
                if (o != null) codes.add(o.toString());
            }
            if (codes.isEmpty()) {
                conditions.add("1 = 0");
                return;
            }
            String ph = String.join(",", Collections.nCopies(codes.size(), "?"));
            conditions.add("d.ts_code IN (" + ph + ")");
            params.addAll(codes);
            return;
        }
        if (raw instanceof Map) {
            // 按指数成分股筛选改由网关先展开成代码列表，本服务不再执行跨表子查询
            throw new IllegalArgumentException("按指数筛选要在网关先展开成代码列表，tsCode.type=select 不再支持");
        }
        throw new IllegalArgumentException(
                "tsCode must be str / list / map, got " + raw.getClass().getName());
    }

    private void appendTitleConditions(List<String> conditions, List<Object> params,
                                       List<String> patterns, Map<String, Object> titleMatch) {
        if (patterns != null && titleMatch != null) {
            throw new IllegalArgumentException("titlePatterns and titleMatch are mutually exclusive");
        }
        if (patterns != null) {
            appendTitleLikeGroup(conditions, params, patterns, "OR", false);
            return;
        }
        if (titleMatch != null) {
            appendTitleMatchConditions(conditions, params, titleMatch);
        }
    }

    private void appendTitleMatchConditions(List<String> conditions, List<Object> params,
                                            Map<String, Object> titleMatch) {
        String mode = stringValue(titleMatch.getOrDefault("mode", "contains"));
        if (!"contains".equals(mode)) {
            throw new IllegalArgumentException("titleMatch.mode currently only supports 'contains', got " + mode);
        }

        Object includeModeObj = titleMatch.containsKey("includeMode")
                ? titleMatch.get("includeMode")
                : titleMatch.getOrDefault("include_mode", "any");
        String includeMode = stringValue(includeModeObj);
        String includeJoiner;
        if ("any".equals(includeMode)) {
            includeJoiner = "OR";
        } else if ("all".equals(includeMode)) {
            includeJoiner = "AND";
        } else {
            throw new IllegalArgumentException("titleMatch.includeMode must be any or all, got " + includeMode);
        }

        List<String> include = stringList(titleMatch.get("include"), "titleMatch.include");
        List<String> exclude = stringList(titleMatch.get("exclude"), "titleMatch.exclude");
        if (include.isEmpty() && exclude.isEmpty()) {
            throw new IllegalArgumentException("titleMatch.include/titleMatch.exclude must not both be empty");
        }

        if (!include.isEmpty()) {
            appendTitleLikeGroup(conditions, params, include, includeJoiner, false);
        }
        if (!exclude.isEmpty()) {
            appendTitleLikeGroup(conditions, params, exclude, "OR", true);
        }
    }

    private void appendTitleLikeGroup(List<String> conditions, List<Object> params,
                                      List<String> patterns, String joiner, boolean negated) {
        List<String> cleaned = new ArrayList<>();
        for (String p : patterns) {
            if (p != null && !p.isBlank()) {
                cleaned.add(p.trim());
            }
        }
        if (cleaned.isEmpty()) {
            return;
        }
        String word = "AND".equals(joiner) ? " AND " : " OR ";
        String joined = String.join(word, Collections.nCopies(cleaned.size(), "d.title LIKE ?"));
        conditions.add((negated ? "NOT " : "") + "(" + joined + ")");
        for (String p : cleaned) {
            params.add("%" + p + "%");
        }
    }

    /** 把数据库列名（snake_case）转换成 lowerCamelCase 键，与 records_json 的字段契约一致。 */
    static Map<String, Object> toCamelKeyRecord(Map<String, Object> row) {
        Map<String, Object> converted = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            converted.put(toCamelKey(entry.getKey()), entry.getValue());
        }
        return converted;
    }

    private static String toCamelKey(String column) {
        if (column == null || column.indexOf('_') < 0) {
            return column;
        }
        StringBuilder sb = new StringBuilder(column.length());
        boolean upperNext = false;
        for (char ch : column.toCharArray()) {
            if (ch == '_') {
                upperNext = true;
                continue;
            }
            sb.append(upperNext ? Character.toUpperCase(ch) : ch);
            upperNext = false;
        }
        return sb.toString();
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static List<String> stringList(Object raw, String fieldName) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List)) {
            throw new IllegalArgumentException(fieldName + " must be a list");
        }
        List<String> result = new ArrayList<>();
        for (Object item : (List<?>) raw) {
            if (item == null) {
                throw new IllegalArgumentException(fieldName + " contains null item");
            }
            String s = String.valueOf(item).trim();
            if (s.isEmpty()) {
                throw new IllegalArgumentException(fieldName + " contains blank item");
            }
            result.add(s);
        }
        return result;
    }

    /** 与 Python 侧 date_utils.yyyymmdd_to_ms 对齐：YYYYMMDD → Asia/Shanghai 午夜 Unix 毫秒 */
    private static long yyyymmddToMs(String yyyymmdd) {
        LocalDate d = LocalDate.parse(yyyymmdd, YYYYMMDD);
        ZonedDateTime z = d.atStartOfDay(CST);
        return z.toInstant().toEpochMilli();
    }

    /** SQL + params 一次性返回，避免方法签名过于膨胀。 */
    private static class SqlAndParams {
        final String sql;
        final List<Object> params;

        SqlAndParams(String sql, List<Object> params) {
            this.sql = sql;
            this.params = params;
        }
    }
}
