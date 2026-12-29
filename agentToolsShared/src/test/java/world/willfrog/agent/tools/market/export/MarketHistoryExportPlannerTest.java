package world.willfrog.agent.tools.market.export;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketHistoryExportPlannerTest {

    @Test
    void yearShardsCoverClippedRange() {
        List<MarketHistoryExportShard> shards = MarketHistoryExportPlanner.yearShards(
                MarketHistoryExportKind.stock_daily,
                LocalDate.of(2024, 6, 1),
                LocalDate.of(2025, 2, 1));
        assertEquals(2, shards.size());
        assertEquals("stock_daily_2024", shards.get(0).shardKey());
        assertEquals("20240601", shards.get(0).startYmd());
        assertEquals("20241231", shards.get(0).endYmd());
        assertEquals("stock_daily_2025", shards.get(1).shardKey());
        assertEquals("20250101", shards.get(1).startYmd());
        assertEquals("20250201", shards.get(1).endYmd());
    }

    @Test
    void nextSplitGoesExchangeThenQuarterThenMonth() {
        MarketHistoryExportShard year = new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_daily, "20250101", "20251231", null, "stock_daily_2025");
        List<MarketHistoryExportShard> exchanges = MarketHistoryExportPlanner.nextSplit(year);
        assertEquals(2, exchanges.size());
        assertEquals("SSE", exchanges.get(0).exchange());
        assertEquals("SZSE", exchanges.get(1).exchange());

        List<MarketHistoryExportShard> quarters = MarketHistoryExportPlanner.nextSplit(exchanges.get(0));
        assertEquals(4, quarters.size());
        assertTrue(quarters.get(0).shardKey().endsWith("_Q1"));

        List<MarketHistoryExportShard> months = MarketHistoryExportPlanner.nextSplit(quarters.get(0));
        assertEquals(3, months.size());
        assertTrue(months.get(0).shardKey().contains("202501"));
    }

    @Test
    void unsplitKindsKeepSingleShardKeyedByKindName() {
        List<MarketHistoryExportShard> list = MarketHistoryExportPlanner.yearShards(
                MarketHistoryExportKind.stock_list,
                LocalDate.of(2024, 1, 1),
                LocalDate.of(2025, 12, 31));
        assertEquals(1, list.size());
        assertEquals("stock_list", list.get(0).shardKey());
        assertEquals("20240101", list.get(0).startYmd());
        assertEquals("20251231", list.get(0).endYmd());

        List<MarketHistoryExportShard> names = MarketHistoryExportPlanner.yearShards(
                MarketHistoryExportKind.stock_namechange,
                LocalDate.of(2017, 1, 1),
                LocalDate.of(2025, 12, 31));
        assertEquals(1, names.size());
        assertEquals("stock_namechange", names.get(0).shardKey());
    }

    @Test
    void dividendYearShardsIncludePendingFile() {
        List<MarketHistoryExportShard> shards = MarketHistoryExportPlanner.yearShards(
                MarketHistoryExportKind.stock_dividend,
                LocalDate.of(2024, 1, 1),
                LocalDate.of(2025, 12, 31));
        assertEquals(3, shards.size());
        assertEquals("stock_dividend_2024", shards.get(0).shardKey());
        assertEquals("stock_dividend_2025", shards.get(1).shardKey());
        assertEquals("stock_dividend_pending", shards.get(2).shardKey());
        MarketHistoryExportShard pending = shards.get(2);
        assertTrue(MarketHistoryExportPlanner.isPendingDividend(pending));
        List<MarketHistoryExportShard> byExchange = MarketHistoryExportPlanner.nextSplit(pending);
        assertEquals(2, byExchange.size());
        assertTrue(MarketHistoryExportPlanner.isPendingDividend(byExchange.get(0)));
        assertTrue(MarketHistoryExportPlanner.nextSplit(byExchange.get(0)).isEmpty());
    }

    @Test
    void monthShardCannotSplitFurther() {
        MarketHistoryExportShard month = new MarketHistoryExportShard(
                MarketHistoryExportKind.stock_daily, "20250101", "20250131", "SSE",
                "stock_daily_2025_SSE_Q1_202501");
        assertTrue(MarketHistoryExportPlanner.nextSplit(month).isEmpty());
    }
}
