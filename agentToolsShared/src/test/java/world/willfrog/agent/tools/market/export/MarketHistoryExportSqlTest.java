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
        assertFalse(sql.contains("_BSE"));
    }

    @Test
    void tradeCalendarExcludesBseExchange() {
        MarketHistoryExportShard shard = new MarketHistoryExportShard(
                MarketHistoryExportKind.trade_calendar, "20250101", "20251231", null, "trade_calendar_2025");
        String sql = MarketHistoryExportSql.selectSql(shard);
        assertTrue(sql.contains("exchange NOT IN ('BSE','BJ')"));
    }
}
