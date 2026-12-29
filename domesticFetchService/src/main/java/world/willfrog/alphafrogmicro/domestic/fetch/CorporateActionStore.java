package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONArray;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;

/**
 * A 股分红、涨跌停价、曾用名写入。分红唯一性走表达式唯一索引，不能写进主键。
 */
@Repository
@Slf4j
public class CorporateActionStore {

    public static final String DIVIDEND_ON_CONFLICT =
            "ON CONFLICT (ts_code, end_date, ann_date, div_proc, (COALESCE(ex_date, 0)), (COALESCE(imp_ann_date, 0)))";

    public static final String DIVIDEND_UPSERT_SQL =
            "INSERT INTO alphafrog_stock_dividend ("
                    + "ts_code, end_date, ann_date, div_proc, stk_div, stk_bo_rate, stk_co_rate, "
                    + "cash_div, cash_div_tax, record_date, ex_date, pay_date, div_listdate, "
                    + "imp_ann_date, base_date, base_share) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                    + DIVIDEND_ON_CONFLICT
                    + " DO UPDATE SET stk_div = EXCLUDED.stk_div, stk_bo_rate = EXCLUDED.stk_bo_rate, "
                    + "stk_co_rate = EXCLUDED.stk_co_rate, cash_div = EXCLUDED.cash_div, "
                    + "cash_div_tax = EXCLUDED.cash_div_tax, record_date = EXCLUDED.record_date, "
                    + "pay_date = EXCLUDED.pay_date, div_listdate = EXCLUDED.div_listdate, "
                    + "base_date = EXCLUDED.base_date, base_share = EXCLUDED.base_share, "
                    + "written_at = CURRENT_TIMESTAMP, data_revision = alphafrog_stock_dividend.data_revision + 1";

    public static final String STK_LIMIT_UPSERT_SQL =
            "INSERT INTO alphafrog_stk_limit ("
                    + "ts_code, trade_date, pre_close, up_limit, down_limit, asset_type, exchange) "
                    + "VALUES (?,?,?,?,?,?,?) "
                    + "ON CONFLICT (ts_code, trade_date) DO UPDATE SET "
                    + "pre_close = EXCLUDED.pre_close, up_limit = EXCLUDED.up_limit, "
                    + "down_limit = EXCLUDED.down_limit, asset_type = EXCLUDED.asset_type, "
                    + "exchange = EXCLUDED.exchange, written_at = CURRENT_TIMESTAMP, "
                    + "data_revision = alphafrog_stk_limit.data_revision + 1";

    public static final String NAMECHANGE_UPSERT_SQL =
            "INSERT INTO alphafrog_stock_namechange ("
                    + "ts_code, name, start_date, end_date, ann_date, change_reason) "
                    + "VALUES (?,?,?,?,?,?) "
                    + "ON CONFLICT (ts_code, start_date, name) DO UPDATE SET "
                    + "end_date = EXCLUDED.end_date, ann_date = EXCLUDED.ann_date, "
                    + "change_reason = EXCLUDED.change_reason, written_at = CURRENT_TIMESTAMP, "
                    + "data_revision = alphafrog_stock_namechange.data_revision + 1";

    private final JdbcTemplate jdbcTemplate;

    public CorporateActionStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int storeDividend(JSONArray data, JSONArray fields) {
        if (data == null || fields == null) {
            return -1;
        }
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < data.size(); i++) {
            JSONArray item = data.getJSONArray(i);
            String tsCode = stringField(item, fields, "ts_code");
            Long endDate = dateField(item, fields, "end_date");
            Long annDate = dateField(item, fields, "ann_date");
            String divProc = stringField(item, fields, "div_proc");
            if (tsCode == null || tsCode.isBlank() || endDate == null || annDate == null
                    || divProc == null || divProc.isBlank()) {
                continue;
            }
            rows.add(new Object[]{
                    tsCode, endDate, annDate, divProc,
                    doubleField(item, fields, "stk_div"),
                    doubleField(item, fields, "stk_bo_rate"),
                    doubleField(item, fields, "stk_co_rate"),
                    doubleField(item, fields, "cash_div"),
                    doubleField(item, fields, "cash_div_tax"),
                    dateField(item, fields, "record_date"),
                    dateField(item, fields, "ex_date"),
                    dateField(item, fields, "pay_date"),
                    dateField(item, fields, "div_listdate"),
                    dateField(item, fields, "imp_ann_date"),
                    dateField(item, fields, "base_date"),
                    doubleField(item, fields, "base_share")
            });
        }
        if (rows.isEmpty()) {
            return 0;
        }
        jdbcTemplate.batchUpdate(DIVIDEND_UPSERT_SQL, rows);
        return rows.size();
    }

    public int storeStkLimit(JSONArray data, JSONArray fields) {
        if (data == null || fields == null) {
            return -1;
        }
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < data.size(); i++) {
            JSONArray item = data.getJSONArray(i);
            String tsCode = stringField(item, fields, "ts_code");
            Long tradeDate = dateField(item, fields, "trade_date");
            if (tsCode == null || tsCode.isBlank() || tradeDate == null) {
                continue;
            }
            rows.add(new Object[]{
                    tsCode, tradeDate,
                    doubleField(item, fields, "pre_close"),
                    doubleField(item, fields, "up_limit"),
                    doubleField(item, fields, "down_limit"),
                    stringField(item, fields, "asset_type"),
                    exchangeOf(tsCode)
            });
        }
        if (rows.isEmpty()) {
            return 0;
        }
        jdbcTemplate.batchUpdate(STK_LIMIT_UPSERT_SQL, rows);
        return rows.size();
    }

    public int storeNamechange(JSONArray data, JSONArray fields) {
        if (data == null || fields == null) {
            return -1;
        }
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < data.size(); i++) {
            JSONArray item = data.getJSONArray(i);
            String tsCode = stringField(item, fields, "ts_code");
            String name = stringField(item, fields, "name");
            Long startDate = dateField(item, fields, "start_date");
            if (tsCode == null || tsCode.isBlank() || name == null || name.isBlank() || startDate == null) {
                continue;
            }
            rows.add(new Object[]{
                    tsCode, name, startDate,
                    dateField(item, fields, "end_date"),
                    dateField(item, fields, "ann_date"),
                    stringField(item, fields, "change_reason")
            });
        }
        if (rows.isEmpty()) {
            return 0;
        }
        jdbcTemplate.batchUpdate(NAMECHANGE_UPSERT_SQL, rows);
        return rows.size();
    }

    static Long parseCompactDate(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "null".equalsIgnoreCase(text) || "None".equals(text)) {
            return null;
        }
        if (text.contains("-")) {
            text = text.replace("-", "");
        }
        if (text.contains(".")) {
            text = text.substring(0, text.indexOf('.'));
        }
        if (text.length() > 8) {
            text = text.substring(0, 8);
        }
        if (text.length() != 8) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static String exchangeOf(String tsCode) {
        int dot = tsCode.lastIndexOf('.');
        if (dot < 0 || dot == tsCode.length() - 1) {
            return null;
        }
        return canonicalExchange(tsCode.substring(dot + 1));
    }

    /**
     * 与交易日历、股票列表同一套写法：SSE / SZSE / BSE。
     * 代码后缀 SH / SZ / BJ 分别对应这三项。
     */
    static String canonicalExchange(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.trim().toUpperCase()) {
            case "SH", "SSE" -> "SSE";
            case "SZ", "SZSE" -> "SZSE";
            case "BJ", "BSE" -> "BSE";
            default -> raw.trim().toUpperCase();
        };
    }

    private static String stringField(JSONArray item, JSONArray fields, String name) {
        int index = indexOf(fields, name);
        if (index < 0 || index >= item.size() || item.get(index) == null) {
            return null;
        }
        String text = item.getString(index);
        return text == null || text.isBlank() ? null : text.trim();
    }

    private static Double doubleField(JSONArray item, JSONArray fields, String name) {
        int index = indexOf(fields, name);
        if (index < 0 || index >= item.size() || item.get(index) == null) {
            return null;
        }
        try {
            return item.getDouble(index);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Long dateField(JSONArray item, JSONArray fields, String name) {
        int index = indexOf(fields, name);
        if (index < 0 || index >= item.size()) {
            return null;
        }
        return parseCompactDate(item.get(index));
    }

    private static int indexOf(JSONArray fields, String name) {
        for (int i = 0; i < fields.size(); i++) {
            if (name.equals(fields.getString(i))) {
                return i;
            }
        }
        return -1;
    }
}
