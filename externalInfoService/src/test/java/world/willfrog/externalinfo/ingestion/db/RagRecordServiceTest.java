package world.willfrog.externalinfo.ingestion.db;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
