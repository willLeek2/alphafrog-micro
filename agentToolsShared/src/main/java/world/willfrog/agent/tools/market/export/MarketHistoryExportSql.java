package world.willfrog.agent.tools.market.export;

import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;

final class MarketHistoryExportSql {

    static final String BJ_CODE_EXCLUSION =
            "(%s NOT LIKE '%%.BJ' AND %s NOT LIKE '%%.BSE')";

    private MarketHistoryExportSql() {
    }

    static String selectSql(MarketHistoryExportShard shard) {
        return selectSql(shard, true);
    }

    static String selectSql(MarketHistoryExportShard shard, boolean includeDelisted) {
        MarketHistoryExportKind kind = shard.kind();
        StringBuilder sql = new StringBuilder("SELECT ").append(selectList(kind))
                .append(" FROM ").append(kind.table()).append(" WHERE 1=1");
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
        if (!includeDelisted && kind == MarketHistoryExportKind.stock_list) {
            long endMs = DateConvertUtils.convertDateStrToLong(shard.endYmd(), "yyyyMMdd")
                    + 24L * 60 * 60 * 1000 - 1;
            sql.append(" AND (delist_date IS NULL OR delist_date = 0 OR delist_date > ").append(endMs).append(")");
        }
        return sql.toString();
    }

    static String selectList(MarketHistoryExportKind kind) {
        String dateExpr = dateAsYmd(kind.dateColumn(), kind.dateStorage());
        String type = kind.symbolType() == null ? "NULL" : "'" + kind.symbolType() + "'";
        return switch (kind) {
            case stock_daily -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS trade_date, "
                    + "open, high, low, close, pre_close, change, pct_chg, vol, amount, adj_factor, "
                    + jsonNum("valuation", "pe") + ", " + jsonNum("valuation", "pe_ttm") + ", "
                    + jsonNum("valuation", "pb") + ", " + jsonNum("valuation", "ps") + ", "
                    + jsonNum("valuation", "ps_ttm") + ", " + jsonNum("valuation", "dv_ratio") + ", "
                    + jsonNum("valuation", "dv_ttm") + ", " + jsonNum("share_turnover", "turnover_rate") + ", "
                    + jsonNum("share_turnover", "total_mv") + ", " + jsonNum("share_turnover", "circ_mv") + ", "
                    + hasOhlcExpr();
            case etf_daily -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS trade_date, "
                    + "open, high, low, close, pre_close, change, pct_chg, vol, amount, " + hasOhlcExpr();
            case etf_adj -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS trade_date, adj_factor";
            case fund_nav -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS nav_date, unit_nav, accum_nav";
            case trade_calendar -> dateExpr + " AS cal_date, exchange, is_open, "
                    + dateAsYmd("pre_trade_date_timestamp", MarketHistoryExportKind.DateStorage.EPOCH_MS)
                    + " AS pre_trade_date";
            case index_weight -> "index_code AS ts_code, " + type + " AS symbol_type, "
                    + dateExpr + " AS trade_date, con_code, weight";
            case sw_member -> "ts_code, " + type + " AS symbol_type, l1_code, l1_name, "
                    + dateExpr + " AS in_date, "
                    + dateAsYmd("out_date", MarketHistoryExportKind.DateStorage.EPOCH_MS) + " AS out_date";
            case stock_list -> "ts_code, " + type + " AS symbol_type, name, area, industry, market, exchange, "
                    + dateExpr + " AS list_date, "
                    + dateAsYmd("delist_date", MarketHistoryExportKind.DateStorage.EPOCH_MS) + " AS delist_date";
            case stock_dividend -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS end_date, "
                    + dateAsYmd("ann_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS ann_date, "
                    + "div_proc, stk_div, cash_div, cash_div_tax, "
                    + dateAsYmd("record_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS record_date, "
                    + dateAsYmd("ex_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS ex_date, "
                    + dateAsYmd("pay_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS pay_date, "
                    + dateAsYmd("imp_ann_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS imp_ann_date";
            case stk_limit -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS trade_date, "
                    + "pre_close, up_limit, down_limit";
            case stock_namechange -> "ts_code, " + type + " AS symbol_type, name, "
                    + dateExpr + " AS start_date, "
                    + dateAsYmd("end_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS end_date, change_reason";
        };
    }

    private static String jsonNum(String column, String key) {
        return "(" + column + "->>'" + key + "')::double precision AS " + key;
    }

    private static String hasOhlcExpr() {
        return "(open IS NOT NULL AND high IS NOT NULL AND low IS NOT NULL AND close IS NOT NULL "
                + "AND vol IS NOT NULL AND vol > 0) AS has_ohlc";
    }

    private static String dateAsYmd(String column, MarketHistoryExportKind.DateStorage storage) {
        if (storage == MarketHistoryExportKind.DateStorage.COMPACT) {
            return "CASE WHEN " + column + " IS NULL OR " + column + " = 0 THEN NULL "
                    + "ELSE to_char(to_date(" + column + "::text, 'YYYYMMDD'), 'YYYYMMDD') END";
        }
        return "CASE WHEN " + column + " IS NULL OR " + column + " <= 0 THEN NULL ELSE to_char("
                + "to_timestamp(" + column + " / 1000.0) AT TIME ZONE 'Asia/Shanghai', 'YYYYMMDD') END";
    }

    private static void appendDatePredicate(StringBuilder sql, MarketHistoryExportKind kind,
                                            String startYmd, String endYmd) {
        if (!kind.splitByYear()) {
            if (kind == MarketHistoryExportKind.sw_member) {
                long startMs = DateConvertUtils.convertDateStrToLong(startYmd, "yyyyMMdd");
                long endMs = DateConvertUtils.convertDateStrToLong(endYmd, "yyyyMMdd");
                sql.append(" AND (in_date IS NULL OR in_date <= ").append(endMs).append(")")
                        .append(" AND (out_date IS NULL OR out_date >= ").append(startMs).append(")");
            }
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

    static String calendarOpenDaysSql(String startYmd, String endYmd) {
        long startMs = DateConvertUtils.convertDateStrToLong(startYmd, "yyyyMMdd");
        long endMs = DateConvertUtils.convertDateStrToLong(endYmd, "yyyyMMdd") + 24L * 60 * 60 * 1000 - 1;
        String dayExpr = "to_char(to_timestamp(cal_date_timestamp / 1000.0) AT TIME ZONE 'Asia/Shanghai', 'YYYYMMDD')";
        return "SELECT " + dayExpr + " AS d FROM alphafrog_trade_calendar"
                + " WHERE exchange = 'SSE' AND is_open = 1"
                + " AND cal_date_timestamp BETWEEN " + startMs + " AND " + endMs
                + " ORDER BY 1";
    }

    static String stockDailyDistinctDaysSql(String startYmd, String endYmd) {
        long startMs = DateConvertUtils.convertDateStrToLong(startYmd, "yyyyMMdd");
        long endMs = DateConvertUtils.convertDateStrToLong(endYmd, "yyyyMMdd") + 24L * 60 * 60 * 1000 - 1;
        String dayExpr = "to_char(to_timestamp(trade_date / 1000.0) AT TIME ZONE 'Asia/Shanghai', 'YYYYMMDD')";
        return "SELECT DISTINCT " + dayExpr + " AS d FROM alphafrog_stock_daily"
                + " WHERE trade_date BETWEEN " + startMs + " AND " + endMs
                + " AND ts_code NOT LIKE '%.BJ' AND ts_code NOT LIKE '%.BSE'"
                + " ORDER BY 1";
    }
}
