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
        StringBuilder sql = new StringBuilder("SELECT ").append(selectList(kind));
        String codeColumn = kind.codeColumn();
        if (kind == MarketHistoryExportKind.etf_daily) {
            sql.append(" FROM alphafrog_domestic_etf_daily d")
                    .append(" LEFT JOIN alphafrog_domestic_etf_adj_factor a")
                    .append(" ON d.ts_code = a.ts_code AND d.trade_date = a.trade_date")
                    .append(" WHERE 1=1");
            codeColumn = "d.ts_code";
            appendDatePredicate(sql, shard, "d.");
        } else {
            sql.append(" FROM ").append(kind.table()).append(" WHERE 1=1");
            appendDatePredicate(sql, shard, "");
        }
        if (kind.hasCodeColumn()) {
            sql.append(" AND ").append(BJ_CODE_EXCLUSION.formatted(codeColumn, codeColumn));
            if (MarketHistoryExportShard.EXCHANGE_SSE.equals(shard.exchange())) {
                sql.append(" AND ").append(codeColumn).append(" LIKE '%.SH'");
            } else if (MarketHistoryExportShard.EXCHANGE_SZSE.equals(shard.exchange())) {
                sql.append(" AND ").append(codeColumn).append(" LIKE '%.SZ'");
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
        sql.append(orderBy(kind));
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
            case etf_daily -> "d.ts_code, " + type + " AS symbol_type, "
                    + dateAsYmd("d.trade_date", kind.dateStorage()) + " AS trade_date, "
                    + "d.open, d.high, d.low, d.close, d.pre_close, d.change, d.pct_chg, d.vol, d.amount, "
                    + "a.adj_factor, " + hasOhlcExpr("d.");
            case etf_adj -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS trade_date, adj_factor";
            case fund_nav -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS nav_date, unit_nav, accum_nav, "
                    + "adj_nav, "
                    + dateAsYmd("ann_date", MarketHistoryExportKind.DateStorage.EPOCH_MS) + " AS ann_date";
            case trade_calendar -> "exchange, " + dateExpr + " AS cal_date, (is_open = 1) AS is_open, "
                    + dateAsYmd("pre_trade_date_timestamp", MarketHistoryExportKind.DateStorage.EPOCH_MS)
                    + " AS pre_trade_date";
            case index_weight -> "index_code, con_code, " + dateExpr + " AS trade_date, weight, "
                    + type + " AS symbol_type";
            case sw_member -> "ts_code, l1_code, l1_name, l2_code, l3_code, "
                    + dateExpr + " AS in_date, "
                    + dateAsYmd("out_date", MarketHistoryExportKind.DateStorage.EPOCH_MS) + " AS out_date, is_new, "
                    + type + " AS symbol_type";
            case stock_list -> "ts_code, symbol, " + type + " AS symbol_type, name, area, industry, market, exchange, "
                    + dateExpr + " AS list_date, "
                    + dateAsYmd("delist_date", MarketHistoryExportKind.DateStorage.EPOCH_MS) + " AS delist_date";
            case stock_dividend -> "ts_code, "
                    + dateAsYmd("end_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS end_date, "
                    + dateAsYmd("ann_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS ann_date, "
                    + "div_proc, stk_div, cash_div, cash_div_tax, "
                    + dateAsYmd("record_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS record_date, "
                    + dateAsYmd("ex_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS ex_date, "
                    + dateAsYmd("pay_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS pay_date, "
                    + dateAsYmd("imp_ann_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS imp_ann_date, "
                    + type + " AS symbol_type";
            case stk_limit -> "ts_code, " + type + " AS symbol_type, " + dateExpr + " AS trade_date, "
                    + "pre_close, up_limit, down_limit, asset_type, " + exchangeAsSseSzse("exchange");
            case stock_namechange -> "ts_code, " + type + " AS symbol_type, name, "
                    + dateExpr + " AS start_date, "
                    + dateAsYmd("end_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS end_date, "
                    + dateAsYmd("ann_date", MarketHistoryExportKind.DateStorage.COMPACT) + " AS ann_date, change_reason";
        };
    }

    /**
     * 把库里可能出现的 SH / SZ / BJ 写成与 stock_list、trade_calendar 相同的 SSE / SZSE / BSE。
     */
    static String exchangeAsSseSzse(String column) {
        return "CASE UPPER(" + column + ")"
                + " WHEN 'SH' THEN 'SSE'"
                + " WHEN 'SSE' THEN 'SSE'"
                + " WHEN 'SZ' THEN 'SZSE'"
                + " WHEN 'SZSE' THEN 'SZSE'"
                + " WHEN 'BJ' THEN 'BSE'"
                + " WHEN 'BSE' THEN 'BSE'"
                + " ELSE " + column
                + " END AS exchange";
    }

    private static String jsonNum(String column, String key) {
        return "(" + column + "->>'" + key + "')::double precision AS " + key;
    }

    private static String hasOhlcExpr() {
        return hasOhlcExpr("");
    }

    private static String hasOhlcExpr(String prefix) {
        return "(" + prefix + "open IS NOT NULL AND " + prefix + "high IS NOT NULL AND "
                + prefix + "low IS NOT NULL AND " + prefix + "close IS NOT NULL "
                + "AND " + prefix + "vol IS NOT NULL AND " + prefix + "vol > 0) AS has_ohlc";
    }

    private static String orderBy(MarketHistoryExportKind kind) {
        return switch (kind) {
            case stock_daily, etf_adj, stk_limit -> " ORDER BY trade_date ASC, ts_code ASC";
            case etf_daily -> " ORDER BY d.trade_date ASC, d.ts_code ASC";
            case fund_nav -> " ORDER BY nav_date ASC, ts_code ASC";
            case trade_calendar -> " ORDER BY cal_date ASC, exchange ASC";
            case index_weight -> " ORDER BY trade_date ASC, index_code ASC";
            case sw_member -> " ORDER BY ts_code ASC, in_date ASC";
            case stock_list -> " ORDER BY ts_code ASC";
            case stock_namechange -> " ORDER BY ts_code ASC, start_date ASC";
            case stock_dividend -> " ORDER BY ex_date ASC, ts_code ASC";
        };
    }

    private static String dateAsYmd(String column, MarketHistoryExportKind.DateStorage storage) {
        if (storage == MarketHistoryExportKind.DateStorage.COMPACT) {
            return "CASE WHEN " + column + " IS NULL OR " + column + " = 0 THEN NULL "
                    + "ELSE to_char(to_date(" + column + "::text, 'YYYYMMDD'), 'YYYYMMDD') END";
        }
        return "CASE WHEN " + column + " IS NULL OR " + column + " <= 0 THEN NULL ELSE to_char("
                + "to_timestamp(" + column + " / 1000.0) AT TIME ZONE 'Asia/Shanghai', 'YYYYMMDD') END";
    }

    private static void appendDatePredicate(StringBuilder sql, MarketHistoryExportShard shard, String columnPrefix) {
        MarketHistoryExportKind kind = shard.kind();
        String startYmd = shard.startYmd();
        String endYmd = shard.endYmd();
        if (MarketHistoryExportPlanner.isPendingDividend(shard)) {
            sql.append(" AND (ex_date IS NULL OR ex_date = 0)");
            return;
        }
        if (!kind.splitByYear()) {
            if (kind == MarketHistoryExportKind.sw_member) {
                long startMs = DateConvertUtils.convertDateStrToLong(startYmd, "yyyyMMdd");
                long endMs = DateConvertUtils.convertDateStrToLong(endYmd, "yyyyMMdd");
                sql.append(" AND (in_date IS NULL OR in_date <= ").append(endMs).append(")")
                        .append(" AND (out_date IS NULL OR out_date >= ").append(startMs).append(")");
            }
            return;
        }
        String dateColumn = columnPrefix + kind.dateColumn();
        if (kind.dateStorage() == MarketHistoryExportKind.DateStorage.COMPACT) {
            sql.append(" AND ").append(dateColumn).append(" BETWEEN ")
                    .append(Long.parseLong(startYmd)).append(" AND ").append(Long.parseLong(endYmd));
            if (kind == MarketHistoryExportKind.stock_dividend) {
                sql.append(" AND ").append(dateColumn).append(" IS NOT NULL AND ").append(dateColumn).append(" <> 0");
            }
            return;
        }
        long startMs = DateConvertUtils.convertDateStrToLong(startYmd, "yyyyMMdd");
        long endMs = DateConvertUtils.convertDateStrToLong(endYmd, "yyyyMMdd") + 24L * 60 * 60 * 1000 - 1;
        sql.append(" AND ").append(dateColumn).append(" BETWEEN ")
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
