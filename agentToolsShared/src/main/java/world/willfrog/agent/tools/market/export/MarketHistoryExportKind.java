package world.willfrog.agent.tools.market.export;

import java.util.Locale;

enum MarketHistoryExportKind {
    stock_daily("alphafrog_stock_daily", "trade_date", DateStorage.EPOCH_MS, "ts_code"),
    etf_daily("alphafrog_domestic_etf_daily", "trade_date", DateStorage.EPOCH_MS, "ts_code"),
    etf_adj("alphafrog_domestic_etf_adj_factor", "trade_date", DateStorage.EPOCH_MS, "ts_code"),
    fund_nav("alphafrog_fund_nav", "nav_date", DateStorage.EPOCH_MS, "ts_code"),
    trade_calendar("alphafrog_trade_calendar", "cal_date_timestamp", DateStorage.EPOCH_MS, null),
    index_weight("alphafrog_index_weight", "trade_date", DateStorage.EPOCH_MS, "index_code"),
    sw_member("alphafrog_index_sw_member", "in_date", DateStorage.EPOCH_MS, "ts_code"),
    stock_list("alphafrog_stock_info", "list_date", DateStorage.EPOCH_MS, "ts_code"),
    stock_dividend("alphafrog_stock_dividend", "end_date", DateStorage.COMPACT, "ts_code"),
    stk_limit("alphafrog_stk_limit", "trade_date", DateStorage.COMPACT, "ts_code"),
    stock_namechange("alphafrog_stock_namechange", "start_date", DateStorage.COMPACT, "ts_code");

    enum DateStorage { EPOCH_MS, COMPACT }

    private final String table;
    private final String dateColumn;
    private final DateStorage dateStorage;
    private final String codeColumn;

    MarketHistoryExportKind(String table, String dateColumn, DateStorage dateStorage, String codeColumn) {
        this.table = table;
        this.dateColumn = dateColumn;
        this.dateStorage = dateStorage;
        this.codeColumn = codeColumn;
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
