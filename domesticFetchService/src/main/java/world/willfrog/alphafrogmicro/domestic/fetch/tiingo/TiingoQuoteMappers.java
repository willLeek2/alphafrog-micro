package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.crypto.CryptoDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.fx.FxDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsCorporateAction;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 把 Tiingo JSON 映射到 persistence POJO。成交量 0 是合法行情，不丢弃。
 */
public final class TiingoQuoteMappers {

    private TiingoQuoteMappers() {
    }

    public static List<UsStockDaily> stockDailies(String tsCode, String json) {
        List<UsStockDaily> rows = new ArrayList<>();
        JSONArray array = parseArray(json);
        if (array == null) {
            return rows;
        }
        for (int i = 0; i < array.size(); i++) {
            JSONObject obj = array.getJSONObject(i);
            LocalDate tradeDate = MarketDateMillis.parseIsoDate(obj.getString("date"));
            if (tradeDate == null) {
                continue;
            }
            UsStockDaily row = new UsStockDaily();
            row.setTsCode(tsCode);
            row.setTradeDate(tradeDate);
            row.setOpen(obj.getDouble("open"));
            row.setHigh(obj.getDouble("high"));
            row.setLow(obj.getDouble("low"));
            row.setClose(obj.getDouble("close"));
            row.setVolume(obj.getLong("volume"));
            row.setAdjOpen(obj.getDouble("adjOpen"));
            row.setAdjHigh(obj.getDouble("adjHigh"));
            row.setAdjLow(obj.getDouble("adjLow"));
            row.setAdjClose(obj.getDouble("adjClose"));
            row.setAdjVolume(obj.getLong("adjVolume"));
            row.setDivCash(obj.getDouble("divCash"));
            row.setSplitFactor(obj.getDouble("splitFactor"));
            rows.add(row);
        }
        return rows;
    }

    public static Set<LocalDate> tradeDates(String json) {
        Set<LocalDate> dates = new LinkedHashSet<>();
        for (UsStockDaily row : stockDailies("SPY.US", json)) {
            dates.add(row.getTradeDate());
        }
        return dates;
    }

    public static List<UsFundNav> fundNavs(String tsCode, String json) {
        List<UsFundNav> rows = new ArrayList<>();
        for (UsStockDaily daily : stockDailies(tsCode, json)) {
            UsFundNav nav = new UsFundNav();
            nav.setTsCode(tsCode);
            nav.setNavDate(daily.getTradeDate());
            nav.setUnitNav(daily.getClose());
            nav.setAdjNav(daily.getAdjClose());
            nav.setDivCash(daily.getDivCash());
            nav.setSplitFactor(daily.getSplitFactor());
            nav.setVolume(daily.getVolume());
            rows.add(nav);
        }
        return rows;
    }

    public static List<FxDaily> fxDailies(String tsCode, String ticker, String json) {
        List<FxDaily> rows = new ArrayList<>();
        JSONArray array = parseArray(json);
        if (array == null) {
            return rows;
        }
        for (int i = 0; i < array.size(); i++) {
            JSONObject obj = array.getJSONObject(i);
            LocalDate tradeDate = MarketDateMillis.parseIsoDate(obj.getString("date"));
            if (tradeDate == null) {
                continue;
            }
            FxDaily row = new FxDaily();
            row.setTsCode(tsCode);
            row.setTicker(ticker);
            row.setTradeDate(tradeDate);
            row.setOpen(obj.getDouble("open"));
            row.setHigh(obj.getDouble("high"));
            row.setLow(obj.getDouble("low"));
            row.setClose(obj.getDouble("close"));
            rows.add(row);
        }
        return rows;
    }

    public static List<CryptoDaily> cryptoDailies(String tsCode, String json) {
        List<CryptoDaily> rows = new ArrayList<>();
        JSONArray array = parseArray(json);
        if (array == null) {
            return rows;
        }
        for (int i = 0; i < array.size(); i++) {
            JSONObject envelope = array.getJSONObject(i);
            String ticker = envelope.getString("ticker");
            if (ticker == null || ticker.isBlank()) {
                ticker = TiingoTsCodeNormalizer.toTiingoCryptoTicker(tsCode);
            }
            JSONArray priceData = envelope.getJSONArray("priceData");
            if (priceData == null) {
                appendCryptoBar(rows, tsCode, ticker, envelope);
                continue;
            }
            for (int j = 0; j < priceData.size(); j++) {
                JSONObject bar = priceData.getJSONObject(j);
                bar.put("ticker", ticker);
                bar.put("baseCurrency", envelope.getString("baseCurrency"));
                bar.put("quoteCurrency", envelope.getString("quoteCurrency"));
                appendCryptoBar(rows, tsCode, ticker, bar);
            }
        }
        return rows;
    }

    public static List<UsCorporateAction> splits(String json) {
        List<UsCorporateAction> rows = new ArrayList<>();
        JSONArray array = parseArray(json);
        if (array == null) {
            return rows;
        }
        for (int i = 0; i < array.size(); i++) {
            JSONObject obj = array.getJSONObject(i);
            LocalDate exDate = MarketDateMillis.parseIsoDate(obj.getString("exDate"));
            String ticker = obj.getString("ticker");
            if (exDate == null || ticker == null || ticker.isBlank()) {
                continue;
            }
            UsCorporateAction row = new UsCorporateAction();
            row.setTsCode(TiingoTsCodeNormalizer.normalizeUsEquity(ticker));
            row.setActionType("split");
            Double factor = obj.getDouble("splitFactor");
            if (factor == null && obj.getDouble("splitTo") != null && obj.getDouble("splitFrom") != null
                    && obj.getDouble("splitFrom") != 0d) {
                factor = obj.getDouble("splitTo") / obj.getDouble("splitFrom");
            }
            row.setAmountOrFactor(factor);
            row.setExDate(exDate);
            row.setRawPayloadJson(obj.toJSONString());
            rows.add(row);
        }
        return rows;
    }

    public static List<UsCorporateAction> distributions(String json) {
        List<UsCorporateAction> rows = new ArrayList<>();
        JSONArray array = parseArray(json);
        if (array == null) {
            return rows;
        }
        for (int i = 0; i < array.size(); i++) {
            JSONObject obj = array.getJSONObject(i);
            LocalDate exDate = MarketDateMillis.parseIsoDate(obj.getString("exDate"));
            String ticker = obj.getString("ticker");
            if (exDate == null || ticker == null || ticker.isBlank()) {
                continue;
            }
            UsCorporateAction row = new UsCorporateAction();
            row.setTsCode(TiingoTsCodeNormalizer.normalizeUsEquity(ticker));
            row.setActionType("dividend");
            row.setAmountOrFactor(obj.getDouble("distribution"));
            row.setExDate(exDate);
            row.setDeclarationDate(MarketDateMillis.parseIsoDate(obj.getString("declarationDate")));
            row.setRecordDate(MarketDateMillis.parseIsoDate(obj.getString("recordDate")));
            row.setPayDate(MarketDateMillis.parseIsoDate(
                    firstNonBlank(obj.getString("payDate"), obj.getString("paymentDate"))));
            row.setRawPayloadJson(obj.toJSONString());
            rows.add(row);
        }
        return rows;
    }

    public static void applyMeta(JSONObject meta,
                                 world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo info) {
        if (meta == null || info == null) {
            return;
        }
        if (meta.getString("name") != null) {
            info.setName(meta.getString("name"));
        }
        if (meta.getString("description") != null) {
            info.setDescription(meta.getString("description"));
        }
        String perma = firstNonBlank(meta.getString("permaTicker"), meta.getString("permaticker"));
        if (perma != null) {
            info.setPermaTicker(perma);
        }
        String figi = firstNonBlank(meta.getString("openFIGI"), meta.getString("openFigi"), meta.getString("openfigi"));
        if (figi != null) {
            info.setOpenFigi(figi);
        }
    }

    public static void applyMeta(JSONObject meta,
                                 world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo info) {
        if (meta == null || info == null) {
            return;
        }
        if (meta.getString("name") != null) {
            info.setName(meta.getString("name"));
        }
        if (meta.getString("description") != null) {
            info.setDescription(meta.getString("description"));
        }
        String perma = firstNonBlank(meta.getString("permaTicker"), meta.getString("permaticker"));
        if (perma != null) {
            info.setPermaTicker(perma);
        }
        String figi = firstNonBlank(meta.getString("openFIGI"), meta.getString("openFigi"), meta.getString("openfigi"));
        if (figi != null) {
            info.setOpenFigi(figi);
        }
    }

    private static void appendCryptoBar(List<CryptoDaily> rows, String tsCode, String ticker, JSONObject bar) {
        LocalDate tradeDate = MarketDateMillis.parseIsoDate(bar.getString("date"));
        if (tradeDate == null) {
            return;
        }
        CryptoDaily row = new CryptoDaily();
        row.setTsCode(tsCode);
        row.setTicker(ticker);
        row.setBaseCurrency(bar.getString("baseCurrency"));
        row.setQuoteCurrency(bar.getString("quoteCurrency"));
        row.setTradeDate(tradeDate);
        row.setOpen(bar.getDouble("open"));
        row.setHigh(bar.getDouble("high"));
        row.setLow(bar.getDouble("low"));
        row.setClose(bar.getDouble("close"));
        row.setVolume(bar.getDouble("volume"));
        row.setVolumeNotional(bar.getDouble("volumeNotional"));
        Long trades = bar.getLong("tradesDone");
        if (trades == null) {
            trades = bar.getLong("tradeCount");
        }
        row.setTradeCount(trades);
        rows.add(row);
    }

    private static JSONArray parseArray(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        Object parsed = JSON.parse(json);
        if (parsed instanceof JSONArray array) {
            return array;
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
