package world.willfrog.externalinfo.ingestion.db;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RagRecordServiceTest {

    @Test
    void titlePatternsUseOrContains() {
        CapturedQuery captured = runFindUnprocessed(req -> {
            req.setDocType("announcement");
            req.setTitlePatterns(List.of("年度报告", "年报"));
        });

        assertTrue(captured.sql.contains("(d.title LIKE ? OR d.title LIKE ?)"));
        assertArrayEquals(new Object[]{"%年度报告%", "%年报%", 50, 0}, captured.params);
    }

    @Test
    void titleMatchIncludeExcludeUsesContainsAndNotContains() {
        CapturedQuery captured = runFindUnprocessed(req -> {
            req.setDocType("announcement");
            req.setTitleMatch(Map.of(
                    "mode", "contains",
                    "include", List.of("年度报告"),
                    "exclude", List.of("摘要", "英文版")
            ));
        });

        assertTrue(captured.sql.contains("(d.title LIKE ?)"));
        assertTrue(captured.sql.contains("NOT (d.title LIKE ? OR d.title LIKE ?)"));
        assertArrayEquals(new Object[]{"%年度报告%", "%摘要%", "%英文版%", 50, 0}, captured.params);
    }

    @Test
    void titleMatchIncludeModeAllUsesAnd() {
        CapturedQuery captured = runFindUnprocessed(req -> {
            req.setDocType("announcement");
            req.setTitleMatch(Map.of(
                    "mode", "contains",
                    "includeMode", "all",
                    "include", List.of("2024", "年度报告")
            ));
        });

        assertTrue(captured.sql.contains("(d.title LIKE ? AND d.title LIKE ?)"));
        assertArrayEquals(new Object[]{"%2024%", "%年度报告%", 50, 0}, captured.params);
    }

    @Test
    void titleMatchExcludeOnlyUsesNotContains() {
        CapturedQuery captured = runFindUnprocessed(req -> {
            req.setDocType("announcement");
            req.setTitleMatch(Map.of(
                    "mode", "contains",
                    "exclude", List.of("摘要")
            ));
        });

        assertTrue(captured.sql.contains("NOT (d.title LIKE ?)"));
        assertArrayEquals(new Object[]{"%摘要%", 50, 0}, captured.params);
    }

    @Test
    void titlePatternsAndTitleMatchAreMutuallyExclusive() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);
        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("announcement");
        req.setTitlePatterns(List.of("年度报告"));
        req.setTitleMatch(Map.of("mode", "contains", "include", List.of("年度报告")));

        assertThrows(IllegalArgumentException.class, () -> service.findUnprocessed(req));
    }

    @Test
    void emptyTitlePatternsAndTitleMatchAreStillMutuallyExclusive() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);
        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("announcement");
        req.setTitlePatterns(List.of());
        req.setTitleMatch(Map.of("mode", "contains", "include", List.of("年度报告")));

        assertThrows(IllegalArgumentException.class, () -> service.findUnprocessed(req));
    }

    @Test
    void titleMatchRejectsUnsupportedMode() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);
        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("announcement");
        req.setTitleMatch(Map.of("mode", "regex", "include", List.of(".*年度报告")));

        assertThrows(IllegalArgumentException.class, () -> service.findUnprocessed(req));
    }

    @Test
    void titleMatchRejectsUnsupportedIncludeMode() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);
        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("announcement");
        req.setTitleMatch(Map.of(
                "mode", "contains",
                "includeMode", "none",
                "include", List.of("年度报告")
        ));

        assertThrows(IllegalArgumentException.class, () -> service.findUnprocessed(req));
    }

    @Test
    void emptyTitleMatchRejects() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);
        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("announcement");
        req.setTitleMatch(Map.of());

        assertThrows(IllegalArgumentException.class, () -> service.findUnprocessed(req));
    }

    @Test
    void findDocTypeByOssUrlShouldHitAnnouncementTableFirst() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.<Map<String, Object>>of(Map.<String, Object>of("exists", 1)));
        RagRecordService service = new RagRecordService(jdbcTemplate);

        assertEquals(Optional.of("announcement"), service.findDocTypeByOssUrl(" bucket/ann/1.md "));

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> paramsCaptor = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).queryForList(sqlCaptor.capture(), paramsCaptor.capture());
        assertTrue(sqlCaptor.getValue().contains("alphafrog_rag_announcement"));
        assertTrue(sqlCaptor.getValue().contains("oss_url = ?"));
        assertArrayEquals(new Object[]{"bucket/ann/1.md"}, paramsCaptor.getValue());
    }

    @Test
    void findDocTypeByOssUrlShouldFallbackToResearchReportTable() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(), List.<Map<String, Object>>of(Map.<String, Object>of("exists", 1)));
        RagRecordService service = new RagRecordService(jdbcTemplate);

        assertEquals(Optional.of("research_report"), service.findDocTypeByOssUrl("bucket/research/1.md"));

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> paramsCaptor = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate, times(2)).queryForList(sqlCaptor.capture(), paramsCaptor.capture());
        List<String> sqls = sqlCaptor.getAllValues();
        assertTrue(sqls.get(0).contains("alphafrog_rag_announcement"));
        assertTrue(sqls.get(1).contains("alphafrog_rag_research_report"));
        assertTrue(sqls.get(1).contains("oss_url = ?"));
        for (Object[] params : paramsCaptor.getAllValues()) {
            assertArrayEquals(new Object[]{"bucket/research/1.md"}, params);
        }
    }

    @Test
    void findDocTypeByOssUrlShouldReturnEmptyWhenNeitherTableMatches() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        RagRecordService service = new RagRecordService(jdbcTemplate);

        assertEquals(Optional.empty(), service.findDocTypeByOssUrl("bucket/other/1.md"));
        verify(jdbcTemplate, times(2)).queryForList(anyString(), any(Object[].class));
    }

    @Test
    void findDocTypeByOssUrlShouldReturnEmptyForBlankUrlWithoutQuery() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);

        assertEquals(Optional.empty(), service.findDocTypeByOssUrl("  "));
        assertEquals(Optional.empty(), service.findDocTypeByOssUrl(null));
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void selectTsCodeShouldBeRejectedWithoutTouchingIndexWeightTable() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);
        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("announcement");
        req.setTsCode(Map.of(
                "type", "select",
                "conditions", Map.of("index_codes", List.of("000300.SH"))));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.findUnprocessed(req));
        assertTrue(error.getMessage().contains("tsCode.type=select 不再支持"));
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void generatedSqlShouldNeverReferenceIndexWeightTable() {
        CapturedQuery captured = runFindUnprocessed(req -> {
            req.setDocType("announcement");
            req.setTsCode(List.of("600519.SH", "000858.SZ"));
        });

        assertFalse(captured.sql.contains("alphafrog_index_weight"));
        assertTrue(captured.sql.contains("d.ts_code IN (?,?)"));
    }

    @Test
    void defaultStageShouldKeepPendingCondition() {
        CapturedQuery captured = runFindUnprocessed(req -> req.setDocType("announcement"));

        assertTrue(captured.sql.contains("d.vectorized = FALSE"));
        assertTrue(captured.sql.contains("d.oss_url IS NULL"));
        assertFalse(captured.sql.contains("d.oss_url IS NOT NULL"));
    }

    @Test
    void uploadedStageShouldRequireUploadedOssUrl() {
        CapturedQuery captured = runFindUnprocessed(req -> {
            req.setDocType("research_report");
            req.setStage("uploaded");
        });

        assertTrue(captured.sql.contains("d.vectorized = FALSE"));
        assertTrue(captured.sql.contains("d.oss_url IS NOT NULL"));
        assertFalse(captured.sql.contains("d.oss_url IS NULL"));
    }

    @Test
    void unknownStageShouldBeRejected() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);
        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("announcement");
        req.setStage("done");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.findUnprocessed(req));
        assertTrue(error.getMessage().contains("stage"));
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void selectShouldIncludeOssUrlColumnForBothTablesAndIndNameForReportOnly() {
        CapturedQuery announcement = runFindUnprocessed(req -> req.setDocType("announcement"));
        assertTrue(announcement.sql.contains("SELECT d.id, d.ts_code, d.ann_date, d.title, d.url, d.oss_url"));
        // ind_name（行业名称）是研报表才有的列，公告分支的 SELECT 不能带出来
        assertFalse(announcement.sql.contains("ind_name"));

        CapturedQuery report = runFindUnprocessed(req -> req.setDocType("research_report"));
        assertTrue(report.sql.contains(
                "SELECT d.id, d.ts_code, d.trade_date, d.title, d.abstr, d.ind_name, d.url, d.oss_url"));
    }

    @Test
    void findUnprocessedShouldKeepColumnNames() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", 7L);
        row.put("ts_code", "600519.SH");
        row.put("ann_date", 1739462400000L);
        row.put("title", "年度报告");
        row.put("url", "http://example/a.pdf");
        row.put("oss_url", "alphafrog-rag/ann/600519.SH/20250213_年度报告.md");
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(row));
        RagRecordService service = new RagRecordService(jdbcTemplate);

        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("announcement");
        // 这条用例证明的是服务端不再改写键名；JDBC 驱动以列标签（原表列名）作为 Map 的键这一层
        // 属于 Spring JdbcTemplate.queryForList 的既定行为，只能到远程环境用真实数据库核对
        List<Map<String, Object>> records = service.findUnprocessed(req);

        assertEquals(1, records.size());
        Map<String, Object> record = records.get(0);
        assertEquals(7L, record.get("id"));
        assertEquals("600519.SH", record.get("ts_code"));
        assertEquals(1739462400000L, record.get("ann_date"));
        assertEquals("年度报告", record.get("title"));
        assertEquals("alphafrog-rag/ann/600519.SH/20250213_年度报告.md", record.get("oss_url"));
        // 入库脚本按原表列名读取，服务端不得改成驼峰键
        assertFalse(record.containsKey("tsCode"));
        assertFalse(record.containsKey("ossUrl"));
    }

    @Test
    void findUnprocessedShouldKeepIndNameForResearchReport() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", 9L);
        row.put("ts_code", "600519.SH");
        row.put("trade_date", 1739462400000L);
        row.put("title", "食品饮料行业深度报告");
        row.put("abstr", "摘要");
        row.put("ind_name", "食品饮料");
        row.put("url", "http://example/r.pdf");
        row.put("oss_url", "alphafrog-rag/research/600519.SH/20250213_食品饮料行业深度报告.md");
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(row));
        RagRecordService service = new RagRecordService(jdbcTemplate);

        RagRecordListRequest req = new RagRecordListRequest();
        req.setDocType("research_report");
        // 同公告分支的道理：queryForList 以 JDBC 列标签作为 Map 的键，服务端不改写键名；
        // 研报 SELECT 多查出来的 ind_name（行业名称）也要原样出现在记录里
        List<Map<String, Object>> records = service.findUnprocessed(req);

        assertEquals(1, records.size());
        assertEquals("食品饮料", records.get(0).get("ind_name"));
        assertFalse(records.get(0).containsKey("indName"));
    }

    @Test
    void countByStageShouldQueryAllThreeStages() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject(anyString(), eq(Long.class)))
                .thenReturn(4L, 2L, 9L);
        RagRecordService service = new RagRecordService(jdbcTemplate);

        RagRecordService.StageCounts counts = service.countByStage("announcement");

        assertEquals("announcement", counts.docType());
        assertEquals(4L, counts.pending());
        assertEquals(2L, counts.uploadedNotVectorized());
        assertEquals(9L, counts.vectorized());

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate, times(3)).queryForObject(sqlCaptor.capture(), eq(Long.class));
        List<String> sqls = sqlCaptor.getAllValues();
        assertTrue(sqls.get(0).contains("alphafrog_rag_announcement"));
        assertTrue(sqls.get(0).contains("vectorized = FALSE AND oss_url IS NULL"));
        assertTrue(sqls.get(1).contains("vectorized = FALSE AND oss_url IS NOT NULL"));
        assertTrue(sqls.get(2).contains("vectorized = TRUE"));
    }

    @Test
    void countByStageShouldRejectUnknownDocType() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RagRecordService service = new RagRecordService(jdbcTemplate);

        assertThrows(IllegalArgumentException.class, () -> service.countByStage("news"));
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void listVectorizedShouldReturnIdAndOssUrlWithCamelKey() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", 12L);
        row.put("oss_url", "alphafrog-rag/research/600519.SH/20250213_x.md");
        when(jdbcTemplate.queryForList(anyString())).thenReturn(List.of(row));
        RagRecordService service = new RagRecordService(jdbcTemplate);

        List<Map<String, Object>> rows = service.listVectorized("research_report");

        assertEquals(1, rows.size());
        assertEquals(12L, rows.get(0).get("id"));
        assertEquals("alphafrog-rag/research/600519.SH/20250213_x.md", rows.get(0).get("ossUrl"));

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).queryForList(sqlCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertTrue(sql.contains("alphafrog_rag_research_report"));
        assertTrue(sql.contains("SELECT d.id, d.oss_url"));
        assertTrue(sql.contains("WHERE d.vectorized = TRUE"));
    }

    private CapturedQuery runFindUnprocessed(RequestCustomizer customizer) {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        RagRecordService service = new RagRecordService(jdbcTemplate);
        RagRecordListRequest req = new RagRecordListRequest();
        customizer.customize(req);

        service.findUnprocessed(req);

        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> paramsCaptor = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).queryForList(sqlCaptor.capture(), paramsCaptor.capture());
        return new CapturedQuery(sqlCaptor.getValue(), paramsCaptor.getValue());
    }

    private interface RequestCustomizer {
        void customize(RagRecordListRequest req);
    }

    private record CapturedQuery(String sql, Object[] params) {
    }
}
