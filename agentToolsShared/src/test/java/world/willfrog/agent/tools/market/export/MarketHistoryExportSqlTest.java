package world.willfrog.agent.tools.market.export;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketHistoryExportSqlTest {

    @Test
    void stockDailyExcludesBeijingAndCanFilterSse() {
        MarketHistoryExportShard shard = new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_daily, "20250101", "20251231", "SSE", "stock_daily_2025_SSE");
        String sql = MarketHistoryExportSql.selectSql(shard);
        assertTrue(sql.contains("alphafrog_stock_daily"));
        assertTrue(sql.contains("NOT LIKE '%.BJ'"));
        assertTrue(sql.contains("NOT LIKE '%.BSE'"));
        assertTrue(sql.contains("LIKE '%.SH'"));
        assertTrue(sql.contains("AS trade_date"));
        assertTrue(sql.contains("AS has_ohlc"));
        assertTrue(sql.contains("AS symbol_type"));
        assertTrue(sql.contains("YYYYMMDD"));
        assertFalse(sql.contains("_BSE"));
    }

    @Test
    void stockListDoesNotCutByListDateYear() {
        MarketHistoryExportShard shard = new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_list, "20250101", "20251231", null, "stock_list");
        String sql = MarketHistoryExportSql.selectSql(shard, true);
        assertTrue(sql.contains("alphafrog_stock_info"));
        assertFalse(sql.contains("list_date BETWEEN"));
        assertTrue(sql.contains("AS list_date"));
        assertTrue(sql.contains("AS delist_date"));
    }

    @Test
    void stockNamechangeDoesNotCutByStartDateYear() {
        MarketHistoryExportShard shard = new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_namechange, "20250101", "20251231", null, "stock_namechange");
        String sql = MarketHistoryExportSql.selectSql(shard);
        assertFalse(sql.contains("start_date BETWEEN"));
        assertTrue(sql.contains("AS start_date"));
    }

    @Test
    void tradeCalendarExcludesBseExchange() {
        MarketHistoryExportShard shard = new MarketHistoryExportShard(
                MarketHistoryExportKind.trade_calendar, "20250101", "20251231", null, "trade_calendar_2025");
        String sql = MarketHistoryExportSql.selectSql(shard);
        assertTrue(sql.contains("exchange NOT IN ('BSE','BJ')"));
    }
}
