package world.willfrog.agent.tools.market.export;

record MarketHistoryExportShard(
        MarketHistoryExportKind kind,
        String startYmd,
        String endYmd,
        String exchange,
        String shardKey
) {
    static final String EXCHANGE_SSE = "SSE";
    static final String EXCHANGE_SZSE = "SZSE";

    MarketHistoryExportShard withExchange(String nextExchange) {
        return new MarketHistoryExportShard(kind, startYmd, endYmd, nextExchange,
                shardKey + "_" + nextExchange);
    }

    MarketHistoryExportShard withRange(String start, String end, String suffix) {
        return new MarketHistoryExportShard(kind, start, end, exchange, shardKey + "_" + suffix);
    }
}
