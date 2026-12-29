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
        assertTrue(sql.contains("(is_open = 1) AS is_open"));
        assertTrue(sql.indexOf("exchange") < sql.indexOf("AS cal_date"));
        assertTrue(sql.contains("ORDER BY cal_date ASC, exchange ASC"));
    }

    @Test
    void etfDailyLeftJoinsAdjFactorAndOrdersByTradeDate() {
        MarketHistoryExportShard shard = new MarketHistoryExportShard(
                MarketHistoryExportKind.etf_daily, "20250101", "20251231", null, "etf_daily_2025");
        String sql = MarketHistoryExportSql.selectSql(shard);
        assertTrue(sql.contains("LEFT JOIN alphafrog_domestic_etf_adj_factor"));
        assertTrue(sql.contains("a.adj_factor"));
        assertTrue(sql.contains("ORDER BY d.trade_date ASC, d.ts_code ASC"));
    }

    @Test
    void lockedKindColumnsAndSortKeysArePresent() {
        assertTrue(MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.fund_nav, "20250101", "20251231", null, "fund_nav_2025"))
                .contains("adj_nav"));
        assertTrue(MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.fund_nav, "20250101", "20251231", null, "fund_nav_2025"))
                .contains("AS ann_date"));
        assertTrue(MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.fund_nav, "20250101", "20251231", null, "fund_nav_2025"))
                .contains("ORDER BY nav_date ASC, ts_code ASC"));
        String sw = MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.sw_member, "20250101", "20251231", null, "sw_member"));
        assertTrue(sw.contains("l2_code"));
        assertTrue(sw.contains("l3_code"));
        assertTrue(sw.contains("is_new"));
        assertTrue(sw.indexOf("AS out_date") < sw.indexOf("is_new"));
        assertTrue(sw.indexOf("is_new") < sw.lastIndexOf("AS symbol_type"));
        assertTrue(sw.contains("ORDER BY ts_code ASC, in_date ASC"));
        String list = MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_list, "20250101", "20251231", null, "stock_list"), true);
        assertTrue(list.contains("symbol"));
        assertTrue(list.contains("ORDER BY ts_code ASC"));
        String limit = MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.stk_limit, "20250101", "20251231", null, "stk_limit_2025"));
        assertTrue(limit.contains("asset_type"));
        assertTrue(limit.contains("WHEN 'SH' THEN 'SSE'"));
        assertTrue(limit.contains("WHEN 'SZ' THEN 'SZSE'"));
        assertTrue(limit.contains("END AS exchange"));
        assertTrue(limit.contains("ORDER BY trade_date ASC, ts_code ASC"));
        String names = MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_namechange, "20250101", "20251231", null, "stock_namechange"));
        assertTrue(names.contains("AS ann_date"));
        assertTrue(names.contains("ORDER BY ts_code ASC, start_date ASC"));
        String weight = MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.index_weight, "20250101", "20251231", null, "index_weight_2025"));
        assertTrue(weight.contains("index_code"));
        assertFalse(weight.contains("index_code AS ts_code"));
        assertTrue(weight.contains("ORDER BY trade_date ASC, index_code ASC"));
        String dividend = MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_dividend, "20250101", "20251231", null, "stock_dividend_2025"));
        assertTrue(dividend.contains("ORDER BY ex_date ASC, ts_code ASC"));
        assertTrue(dividend.contains("ex_date BETWEEN"));
        assertFalse(dividend.contains("end_date BETWEEN"));
        assertTrue(dividend.indexOf("AS imp_ann_date") < dividend.lastIndexOf("AS symbol_type"));
        String pending = MarketHistoryExportSql.selectSql(new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_dividend, "20250101", "20251231", null,
                MarketHistoryExportPlanner.DIVIDEND_PENDING_KEY));
        assertTrue(pending.contains("ex_date IS NULL OR ex_date = 0"));
        assertFalse(pending.contains("ex_date BETWEEN"));
    }
}
