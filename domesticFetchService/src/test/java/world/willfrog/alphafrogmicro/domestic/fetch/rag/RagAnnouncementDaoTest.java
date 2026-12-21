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
 * 公告元数据 DAO 的单测：用 Mockito 模拟注入的 ragJdbcTemplate，
 * 只核对 SQL 原文、参数顺序、日期转毫秒口径和逐行容错逻辑，不连真实数据库。
 */
@ExtendWith(MockitoExtension.class)
class RagAnnouncementDaoTest {

    /** 代表构造注入 DAO 的 ragJdbcTemplate。 */
    @Mock
    private JdbcTemplate jdbcTemplate;

    private RagAnnouncementDao dao;

    @BeforeEach
    void setUp() {
        dao = new RagAnnouncementDao(jdbcTemplate);
    }

    /** 20240101 在 Asia/Shanghai 时区的当天零点毫秒值，与 DAO 内 SimpleDateFormat 口径一致。 */
    private static long expectedAnnDateMs() {
        return LocalDate.parse("20240101", DateTimeFormatter.BASIC_ISO_DATE)
                .atStartOfDay(ZoneId.of("Asia/Shanghai"))
                .toInstant()
                .toEpochMilli();
    }

    @Test
    void batchUpsertShouldInsertRowWithSixParamsInDaoOrder() {
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(1);

        int inserted = dao.batchUpsert(List.of(List.of(
                "20240101", "600519.SH", "贵州茅台", "某标题", "http://u/1", "2024-01-01 10:00:00")));

        assertThat(inserted).isEqualTo(1);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        // 参数顺序按 DAO 里 update(sql, tsCode, name, annDateMs, title, url, recTime) 逐个核对
        verify(jdbcTemplate).update(sqlCaptor.capture(),
                eq("600519.SH"), eq("贵州茅台"), eq(expectedAnnDateMs()),
                eq("某标题"), eq("http://u/1"), eq("2024-01-01 10:00:00"));
        assertThat(sqlCaptor.getValue().replaceAll("\\s+", " ").trim()).isEqualTo(
                "INSERT INTO alphafrog_rag_announcement (ts_code, company_name, ann_date, title, url, rec_time) "
                        + "VALUES (?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (ts_code, ann_date, title) DO NOTHING");
    }

    @Test
    void batchUpsertShouldSkipRowsWithFewerThanSixFields() {
        int inserted = dao.batchUpsert(List.of(List.of("20240101", "600519.SH", "贵州茅台")));

        assertThat(inserted).isZero();
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void batchUpsertShouldSwallowSingleRowFailureAndContinue() {
        when(jdbcTemplate.update(anyString(), any(Object[].class)))
                .thenThrow(new RuntimeException("第一行连接失败"))
                .thenReturn(1);

        int inserted = dao.batchUpsert(List.of(
                List.of("20240101", "600519.SH", "贵州茅台", "标题一", "http://u/1", "2024-01-01 10:00:00"),
                List.of("20240102", "600519.SH", "贵州茅台", "标题二", "http://u/2", "2024-01-02 10:00:00")));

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

        int count = dao.countByDate("20240101");

        assertThat(count).isEqualTo(3);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).queryForObject(sqlCaptor.capture(), eq(Integer.class), eq(expectedAnnDateMs()));
        assertThat(sqlCaptor.getValue().replaceAll("\\s+", " ").trim()).isEqualTo(
                "SELECT COUNT(*) FROM alphafrog_rag_announcement WHERE ann_date = ?");
    }

    @Test
    void findUnprocessedShouldSelectUnvectorizedRowsWithLimit() {
        List<Map<String, Object>> rows = List.of(Map.of("id", 1L));
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(rows);

        List<Map<String, Object>> result = dao.findUnprocessed(20);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).queryForList(sqlCaptor.capture(), eq(20));
        assertThat(sqlCaptor.getValue().replaceAll("\\s+", " ").trim()).isEqualTo(
                "SELECT id, ts_code, ann_date, title, url FROM alphafrog_rag_announcement "
                        + "WHERE vectorized = FALSE AND oss_url IS NULL ORDER BY id LIMIT ?");
        assertThat(result).isSameAs(rows);
    }
}
