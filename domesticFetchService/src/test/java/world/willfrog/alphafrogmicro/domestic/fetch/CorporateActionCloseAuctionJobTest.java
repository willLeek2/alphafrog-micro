package world.willfrog.alphafrogmicro.domestic.fetch;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CorporateActionCloseAuctionJobTest {

    @Test
    void skipLeafMatchesTaskNameParamsAndTodaySuccess() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(contains("input_params"), eq(Integer.class),
                eq("stk_limit"), anyString(), eq("20251229"))).thenReturn(1);
        CorporateActionCloseAuctionJob job = new CorporateActionCloseAuctionJob(
                mock(DomesticStockFetchServiceImpl.class), jdbc,
                Clock.fixed(Instant.parse("2025-12-29T13:30:00Z"), ZoneId.of("Asia/Shanghai")));

        assertTrue(job.shouldSkipLeaf("stk_limit",
                CorporateActionCloseAuctionJob.jsonParams("trade_date", "20251229"), "20251229"));
        verify(jdbc).queryForObject(contains("status = 'SUCCESS'"), eq(Integer.class),
                eq("stk_limit"), anyString(), eq("20251229"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void truncatedStkLimitFallsBackToPerCode() {
        DomesticStockFetchServiceImpl fetch = mock(DomesticStockFetchServiceImpl.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(fetch.fetchStkLimitByTradeDate(eq("20251229"), anyInt(), anyInt()))
                .thenReturn(DomesticStockFetchServiceImpl.PAGE_TRUNCATED);
        when(jdbc.query(contains("alphafrog_stock_info"), any(RowMapper.class), any(), any()))
                .thenReturn(List.of("600519.SH", "000001.SZ"));
        when(fetch.fetchStkLimitByTsCode(eq("600519.SH"), eq("20251229"), eq("20251229"), anyInt(), anyInt()))
                .thenReturn(1);
        when(fetch.fetchStkLimitByTsCode(eq("000001.SZ"), eq("20251229"), eq("20251229"), anyInt(), anyInt()))
                .thenReturn(1);
        CorporateActionCloseAuctionJob job = new CorporateActionCloseAuctionJob(
                fetch, jdbc, Clock.systemUTC());

        assertEquals(2, job.ingestStkLimitForDay("20251229"));
        verify(fetch).fetchStkLimitByTsCode(eq("600519.SH"), eq("20251229"), eq("20251229"), anyInt(), anyInt());
    }

    @Test
    @SuppressWarnings("unchecked")
    void onePercentGapFallsBackToPerCode() {
        DomesticStockFetchServiceImpl fetch = mock(DomesticStockFetchServiceImpl.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(fetch.fetchStkLimitByTradeDate(eq("20251229"), anyInt(), anyInt())).thenReturn(90);
        when(jdbc.query(contains("alphafrog_stock_info"), any(RowMapper.class), any(), any()))
                .thenReturn(java.util.Collections.nCopies(100, "600519.SH"));
        when(fetch.fetchStkLimitByTsCode(anyString(), anyString(), anyString(), anyInt(), anyInt())).thenReturn(1);
        CorporateActionCloseAuctionJob job = new CorporateActionCloseAuctionJob(
                fetch, jdbc, Clock.systemUTC());

        job.ingestStkLimitForDay("20251229");
        verify(fetch, atLeastOnce()).fetchStkLimitByTsCode(eq("600519.SH"), eq("20251229"), eq("20251229"), anyInt(), anyInt());
    }

    @Test
    void exactMatchDoesNotFallBack() {
        DomesticStockFetchServiceImpl fetch = mock(DomesticStockFetchServiceImpl.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(fetch.fetchStkLimitByTradeDate(eq("20251229"), anyInt(), anyInt())).thenReturn(2);
        when(jdbc.query(contains("alphafrog_stock_info"), any(RowMapper.class), any(), any()))
                .thenReturn(List.of("600519.SH", "000001.SZ"));
        CorporateActionCloseAuctionJob job = new CorporateActionCloseAuctionJob(
                fetch, jdbc, Clock.systemUTC());

        assertEquals(2, job.ingestStkLimitForDay("20251229"));
        verify(fetch, never()).fetchStkLimitByTsCode(anyString(), anyString(), anyString(), anyInt(), anyInt());
    }

    @Test
    void listedCodeSqlIncludesOnExchangeFunds() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(contains("alphafrog_domestic_etf"), any(RowMapper.class), any(), any()))
                .thenReturn(List.of("510300.SH"));
        CorporateActionCloseAuctionJob job = new CorporateActionCloseAuctionJob(
                mock(DomesticStockFetchServiceImpl.class), jdbc, Clock.systemUTC());

        assertEquals(List.of("510300.SH"), job.listListedTsCodes("20251229"));
    }

    @Test
    void dividendScanAlsoCallsImpAnnDate() {
        DomesticStockFetchServiceImpl fetch = mock(DomesticStockFetchServiceImpl.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(contains("input_params"), eq(Integer.class), any(), any(), any()))
                .thenReturn(0);
        when(jdbc.query(contains("is_open"), any(org.springframework.jdbc.core.ResultSetExtractor.class), any()))
                .thenReturn(1);
        when(jdbc.query(contains("cal_date_timestamp"), any(RowMapper.class), any(), any()))
                .thenReturn(List.of());
        when(fetch.fetchStockDividendByAnnDate(anyString(), anyInt(), anyInt())).thenReturn(1);
        when(fetch.fetchStockDividendByImpAnnDate(eq("20251229"), anyInt(), anyInt())).thenReturn(2);
        CorporateActionCloseAuctionJob job = new CorporateActionCloseAuctionJob(
                fetch, jdbc, Clock.systemUTC());

        assertEquals(3, job.fetchDividendAnnDates("20251229"));
        verify(fetch).fetchStockDividendByImpAnnDate(eq("20251229"), anyInt(), anyInt());
    }

    @Test
    void matchingSuccessfulLeafSkipsStkLimitFetch() {
        DomesticStockFetchServiceImpl fetch = mock(DomesticStockFetchServiceImpl.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(contains("input_params"), eq(Integer.class), any(), any(), any()))
                .thenReturn(1);
        CorporateActionCloseAuctionJob job = new CorporateActionCloseAuctionJob(
                fetch, jdbc, Clock.systemUTC());

        assertEquals(0, job.ingestStkLimitForDay("20251229"));
        verify(fetch, never()).fetchStkLimitByTradeDate(anyString(), anyInt(), anyInt());
    }
}
