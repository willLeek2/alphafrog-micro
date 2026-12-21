package world.willfrog.alphafrogmicro.domestic.fetch.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 研报元数据 DAO 的单测：用 Mockito 模拟注入的 ragJdbcTemplate，
 * 只核对 SQL 原文、十字段参数顺序、日期转毫秒口径和逐行容错逻辑，不连真实数据库。
 */
@ExtendWith(MockitoExtension.class)
class RagResearchReportDaoTest {

    /** 代表构造注入 DAO 的 ragJdbcTemplate。 */
    @Mock
    private JdbcTemplate jdbcTemplate;

    private RagResearchReportDao dao;

    @BeforeEach
    void setUp() {
        dao = new RagResearchReportDao(jdbcTemplate);
    }

    /** 20240105 在 Asia/Shanghai 时区的当天零点毫秒值，与 DAO 内 SimpleDateFormat 口径一致。 */
    private static long expectedTradeDateMs() {
        return LocalDate.parse("20240105", DateTimeFormatter.BASIC_ISO_DATE)
                .atStartOfDay(ZoneId.of("Asia/Shanghai"))
                .toInstant()
                .toEpochMilli();
    }

    @Test
    void batchUpsertShouldInsertRowWithTenParamsInDaoOrder() {
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(1);

        int inserted = dao.batchUpsert(List.of(List.of(
                "20240105", "某研报标题", "某摘要内容", "公司研报", "某分析师",
                "贵州茅台", "600519.SH", "某券商", "食品饮料", "http://u/2")));

        assertThat(inserted).isEqualTo(1);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        // 参数顺序按 DAO 里 update(sql, tradeDateMs, title, abstr, reportType, author,
        // stockName, tsCode, instCsname, indName, url) 逐个核对
        verify(jdbcTemplate).update(sqlCaptor.capture(),
                eq(expectedTradeDateMs()), eq("某研报标题"), eq("某摘要内容"), eq("公司研报"), eq("某分析师"),
                eq("贵州茅台"), eq("600519.SH"), eq("某券商"), eq("食品饮料"), eq("http://u/2"));
        assertThat(sqlCaptor.getValue().replaceAll("\\s+", " ").trim()).isEqualTo(
                "INSERT INTO alphafrog_rag_research_report (trade_date, title, abstr, report_type, author, "
                        + "stock_name, ts_code, inst_csname, ind_name, url) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (trade_date, title, inst_csname) DO NOTHING");
    }

    @Test
    void batchUpsertShouldSkipRowsWithFewerThanTenFields() {
        int inserted = dao.batchUpsert(List.of(List.of(
                "20240105", "某研报标题", "某摘要内容", "公司研报", "某分析师",
                "贵州茅台", "600519.SH", "某券商", "食品饮料")));

        assertThat(inserted).isZero();
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void batchUpsertShouldSwallowSingleRowFailureAndContinue() {
        when(jdbcTemplate.update(anyString(), any(Object[].class)))
                .thenThrow(new RuntimeException("第一行连接失败"))
                .thenReturn(1);

        int inserted = dao.batchUpsert(List.of(
                List.of("20240105", "标题一", "摘要一", "公司研报", "某分析师",
                        "贵州茅台", "600519.SH", "某券商", "食品饮料", "http://u/1"),
                List.of("20240106", "标题二", "摘要二", "公司研报", "某分析师",
                        "贵州茅台", "600519.SH", "某券商", "食品饮料", "http://u/2")));

        assertThat(inserted).isEqualTo(1);
        verify(jdbcTemplate, times(2)).update(anyString(), any(Object[].class));
    }

    @Test
    void batchUpsertShouldReturnZeroForEmptyOrNullRecords() {
        assertThat(dao.batchUpsert(List.of())).isZero();
        assertThat(dao.batchUpsert(null)).isZero();
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void countByDateShouldQueryWithZeroOclockEpochMilli() {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), anyLong())).thenReturn(3);

        int count = dao.countByDate("20240105");

        assertThat(count).isEqualTo(3);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).queryForObject(sqlCaptor.capture(), eq(Integer.class), eq(expectedTradeDateMs()));
        assertThat(sqlCaptor.getValue().replaceAll("\\s+", " ").trim()).isEqualTo(
                "SELECT COUNT(*) FROM alphafrog_rag_research_report WHERE trade_date = ?");
    }

    @Test
    void findUnprocessedShouldSelectUnvectorizedRowsWithLimit() {
        List<Map<String, Object>> rows = List.of(Map.of("id", 1L));
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(rows);

        List<Map<String, Object>> result = dao.findUnprocessed(20);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).queryForList(sqlCaptor.capture(), eq(20));
        assertThat(sqlCaptor.getValue().replaceAll("\\s+", " ").trim()).isEqualTo(
                "SELECT id, ts_code, trade_date, title, abstr, url FROM alphafrog_rag_research_report "
                        + "WHERE vectorized = FALSE AND oss_url IS NULL ORDER BY id LIMIT ?");
        assertThat(result).isSameAs(rows);
    }
}
