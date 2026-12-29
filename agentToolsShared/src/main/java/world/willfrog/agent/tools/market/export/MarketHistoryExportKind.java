package world.willfrog.agent.tools.market.export;

import java.util.Locale;

enum MarketHistoryExportKind {
    stock_daily("alphafrog_stock_daily", "trade_date", DateStorage.EPOCH_MS, "ts_code", "stock", true),
    etf_daily("alphafrog_domestic_etf_daily", "trade_date", DateStorage.EPOCH_MS, "ts_code", "etf", true),
    etf_adj("alphafrog_domestic_etf_adj_factor", "trade_date", DateStorage.EPOCH_MS, "ts_code", "etf", true),
    fund_nav("alphafrog_fund_nav", "nav_date", DateStorage.EPOCH_MS, "ts_code", "fund", true),
    trade_calendar("alphafrog_trade_calendar", "cal_date_timestamp", DateStorage.EPOCH_MS, null, null, true),
    index_weight("alphafrog_index_weight", "trade_date", DateStorage.EPOCH_MS, "index_code", "index", true),
    sw_member("alphafrog_index_sw_member", "in_date", DateStorage.EPOCH_MS, "ts_code", "stock", false),
    stock_list("alphafrog_stock_info", "list_date", DateStorage.EPOCH_MS, "ts_code", "stock", false),
    stock_dividend("alphafrog_stock_dividend", "end_date", DateStorage.COMPACT, "ts_code", "stock", true),
    stk_limit("alphafrog_stk_limit", "trade_date", DateStorage.COMPACT, "ts_code", "stock", true),
    stock_namechange("alphafrog_stock_namechange", "start_date", DateStorage.COMPACT, "ts_code", "stock", false);

    enum DateStorage { EPOCH_MS, COMPACT }

    private final String table;
    private final String dateColumn;
    private final DateStorage dateStorage;
    private final String codeColumn;
    private final String symbolType;
    private final boolean splitByYear;

    MarketHistoryExportKind(String table, String dateColumn, DateStorage dateStorage, String codeColumn,
                            String symbolType, boolean splitByYear) {
        this.table = table;
        this.dateColumn = dateColumn;
        this.dateStorage = dateStorage;
        this.codeColumn = codeColumn;
        this.symbolType = symbolType;
        this.splitByYear = splitByYear;
    }

    String table() {
        return table;
    }

    String dateColumn() {
        return dateColumn;
    }

    DateStorage dateStorage() {
        return dateStorage;
    }

    String codeColumn() {
        return codeColumn;
    }

    boolean hasCodeColumn() {
        return codeColumn != null;
    }

    String symbolType() {
        return symbolType;
    }

    boolean splitByYear() {
        return splitByYear;
    }

    static MarketHistoryExportKind parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return valueOf(raw.trim().toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
