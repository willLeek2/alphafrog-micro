package world.willfrog.agent.tools.market.export;

import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;

final class MarketHistoryExportSql {

    static final String BJ_CODE_EXCLUSION =
            "(%s NOT LIKE '%%.BJ' AND %s NOT LIKE '%%.BSE')";

    private MarketHistoryExportSql() {
    }

    static String selectSql(MarketHistoryExportShard shard) {
        MarketHistoryExportKind kind = shard.kind();
        StringBuilder sql = new StringBuilder("SELECT * FROM ").append(kind.table()).append(" WHERE 1=1");
        appendDatePredicate(sql, kind, shard.startYmd(), shard.endYmd());
        if (kind.hasCodeColumn()) {
            sql.append(" AND ").append(BJ_CODE_EXCLUSION.formatted(kind.codeColumn(), kind.codeColumn()));
            if (MarketHistoryExportShard.EXCHANGE_SSE.equals(shard.exchange())) {
                sql.append(" AND ").append(kind.codeColumn()).append(" LIKE '%.SH'");
            } else if (MarketHistoryExportShard.EXCHANGE_SZSE.equals(shard.exchange())) {
                sql.append(" AND ").append(kind.codeColumn()).append(" LIKE '%.SZ'");
            }
        }
        if (kind == MarketHistoryExportKind.trade_calendar) {
            sql.append(" AND exchange NOT IN ('BSE','BJ')");
        }
        return sql.toString();
    }

    private static void appendDatePredicate(StringBuilder sql, MarketHistoryExportKind kind,
                                            String startYmd, String endYmd) {
        if (kind == MarketHistoryExportKind.sw_member) {
            long startMs = DateConvertUtils.convertDateStrToLong(startYmd, "yyyyMMdd");
            long endMs = DateConvertUtils.convertDateStrToLong(endYmd, "yyyyMMdd");
            sql.append(" AND (in_date IS NULL OR in_date <= ").append(endMs).append(")")
                    .append(" AND (out_date IS NULL OR out_date >= ").append(startMs).append(")");
            return;
        }
        if (kind.dateStorage() == MarketHistoryExportKind.DateStorage.COMPACT) {
            sql.append(" AND ").append(kind.dateColumn()).append(" BETWEEN ")
                    .append(Long.parseLong(startYmd)).append(" AND ").append(Long.parseLong(endYmd));
            return;
        }
        long startMs = DateConvertUtils.convertDateStrToLong(startYmd, "yyyyMMdd");
        long endMs = DateConvertUtils.convertDateStrToLong(endYmd, "yyyyMMdd") + 24L * 60 * 60 * 1000 - 1;
        sql.append(" AND ").append(kind.dateColumn()).append(" BETWEEN ")
                .append(startMs).append(" AND ").append(endMs);
    }
}
