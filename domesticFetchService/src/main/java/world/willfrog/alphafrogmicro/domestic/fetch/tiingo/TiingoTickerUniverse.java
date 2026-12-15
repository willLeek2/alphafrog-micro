package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 解析 supported_tickers.zip，并按交易所、资产类型拆分美股/ETF 与共同基金。
 */
public final class TiingoTickerUniverse {

    public static final Set<String> SKIP_EXCHANGES = Set.of("SHG", "SHE", "PINK");
    public static final Set<String> STOCK_EXCHANGES = Set.of(
            "NYSE", "NASDAQ", "NYSE ARCA", "BATS", "AMEX", "NYSE MKT", "IEXG");

    private TiingoTickerUniverse() {
    }

    public record TickerRow(
            String ticker,
            String tsCode,
            String exchange,
            String assetType,
            String priceCurrency,
            LocalDate startDate,
            LocalDate endDate,
            String name,
            String description,
            String permaTicker,
            String openFigi) {

        public boolean isStockOrEtf() {
            return "Stock".equalsIgnoreCase(assetType) || "ETF".equalsIgnoreCase(assetType);
        }

        public boolean isMutualFund() {
            return "Mutual Fund".equalsIgnoreCase(assetType);
        }
    }

    public static List<TickerRow> parseZip(byte[] zipBytes) {
        if (zipBytes == null || zipBytes.length == 0) {
            return List.of();
        }
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName() == null ? "" : entry.getName().toLowerCase(Locale.ROOT);
                if (name.endsWith(".csv") || name.endsWith(".txt") || !name.contains(".")) {
                    byte[] csv = zip.readAllBytes();
                    return parseCsv(csv);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("解析 supported_tickers.zip 失败", e);
        }
        return List.of();
    }

    public static List<TickerRow> parseCsv(byte[] csvBytes) {
        List<TickerRow> rows = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new ByteArrayInputStream(csvBytes), StandardCharsets.UTF_8))) {
            String headerLine = reader.readLine();
            if (headerLine == null) {
                return rows;
            }
            if (headerLine.startsWith("\uFEFF")) {
                headerLine = headerLine.substring(1);
            }
            List<String> headers = splitCsvLine(headerLine);
            Map<String, Integer> index = indexHeaders(headers);
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> cols = splitCsvLine(line);
                TickerRow row = toRow(index, cols);
                if (row != null) {
                    rows.add(row);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("解析 supported_tickers CSV 失败", e);
        }
        return rows;
    }

    public static boolean isSkippedExchange(String exchange) {
        return SKIP_EXCHANGES.contains(normalizeExchange(exchange));
    }

    public static boolean isAllowedStockExchange(String exchange) {
        return STOCK_EXCHANGES.contains(normalizeExchange(exchange));
    }

    public static String normalizeExchange(String exchange) {
        if (exchange == null) {
            return "";
        }
        String normalized = exchange.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        if ("NYSEARCA".equals(normalized) || "ARCA".equals(normalized)) {
            return "NYSE ARCA";
        }
        if ("NYSEMKT".equals(normalized)) {
            return "NYSE MKT";
        }
        return normalized;
    }

    public static boolean acceptStockOrEtf(TickerRow row) {
        return row != null && row.isStockOrEtf()
                && !isSkippedExchange(row.exchange())
                && isAllowedStockExchange(row.exchange());
    }

    public static boolean acceptMutualFund(TickerRow row) {
        return row != null && row.isMutualFund() && !isSkippedExchange(row.exchange());
    }

    /**
     * Tiingo 代码表 {@code endDate} 是该代码最后一根已发布日线的日期，不是摘牌日。
     * 对照日当天该字段通常仍停在上一交易日，因此允许最多 10 个自然日的滞后；
     * 摘牌代码的结束日会停在更早的历史日期。
     */
    public static final int ACTIVE_END_DATE_GRACE_DAYS = 10;

    /**
     * zip 的 {@code endDate} 为空，或相对对照日不超过 {@link #ACTIVE_END_DATE_GRACE_DAYS} 天，视为仍在交易。
     * 与写入信息表时的 {@code is_active} 判定一致。
     */
    public static boolean isActiveOn(TickerRow row, LocalDate today) {
        if (row == null) {
            return false;
        }
        return isActiveEndDate(row.endDate(), today);
    }

    public static boolean isActiveEndDate(LocalDate endDate, LocalDate today) {
        if (today == null) {
            return false;
        }
        if (endDate == null) {
            return true;
        }
        return !endDate.isBefore(today.minusDays(ACTIVE_END_DATE_GRACE_DAYS));
    }

    private static TickerRow toRow(Map<String, Integer> index, List<String> cols) {
        String ticker = col(index, cols, "ticker");
        if (ticker == null || ticker.isBlank()) {
            return null;
        }
        String tsCode = TiingoTsCodeNormalizer.normalizeUsEquity(ticker);
        String tiingoTicker = TiingoTsCodeNormalizer.toTiingoUsTicker(tsCode);
        return new TickerRow(
                tiingoTicker,
                tsCode,
                col(index, cols, "exchange"),
                col(index, cols, "assettype", "asset_type"),
                col(index, cols, "pricecurrency", "price_currency"),
                MarketDateMillis.parseIsoDate(col(index, cols, "startdate", "start_date")),
                MarketDateMillis.parseIsoDate(col(index, cols, "enddate", "end_date")),
                emptyToNull(col(index, cols, "name")),
                emptyToNull(col(index, cols, "description")),
                emptyToNull(col(index, cols, "permaticker", "perma_ticker")),
                emptyToNull(col(index, cols, "openfigi", "open_figi"))
        );
    }

    private static Map<String, Integer> indexHeaders(List<String> headers) {
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            index.put(headers.get(i).trim().toLowerCase(Locale.ROOT).replace("_", ""), i);
        }
        return index;
    }

    private static String col(Map<String, Integer> index, List<String> cols, String... names) {
        for (String name : names) {
            Integer i = index.get(name.toLowerCase(Locale.ROOT).replace("_", ""));
            if (i != null && i < cols.size()) {
                return cols.get(i);
            }
        }
        return null;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static List<String> splitCsvLine(String line) {
        List<String> cols = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (c == ',' && !quoted) {
                cols.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        cols.add(current.toString().trim());
        return cols;
    }
}
