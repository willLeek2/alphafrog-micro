package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.time.LocalDate;
import java.util.Map;

public record TiingoFetchParams(LocalDate startDate, LocalDate endDate, String tsCode) {

    public static TiingoFetchParams scheduled() {
        return new TiingoFetchParams(null, null, null);
    }

    public static TiingoFetchParams from(Map<String, Object> params) {
        if (params == null) {
            return scheduled();
        }
        return new TiingoFetchParams(
                parseDate(params.get("start_date")),
                parseDate(params.get("end_date")),
                blankToNull(params.get("ts_code")));
    }

    public boolean matches(String candidateTsCode) {
        if (tsCode == null || tsCode.isBlank()) {
            return true;
        }
        if (candidateTsCode == null) {
            return false;
        }
        String wanted = canonicalize(tsCode);
        String candidate = canonicalize(candidateTsCode);
        if (wanted.equalsIgnoreCase(candidate)) {
            return true;
        }
        String wantedTicker = stripKnownSuffix(wanted);
        String candidateTicker = stripKnownSuffix(candidate);
        return wanted.equalsIgnoreCase(candidateTicker)
                || candidate.equalsIgnoreCase(wantedTicker)
                || wantedTicker.equalsIgnoreCase(candidateTicker);
    }

    private static String canonicalize(String raw) {
        String trimmed = raw.trim();
        String upper = trimmed.toUpperCase();
        if (upper.endsWith(".FX")) {
            return TiingoTsCodeNormalizer.normalizeFx(trimmed);
        }
        if (upper.endsWith(".CRYPTO")) {
            return TiingoTsCodeNormalizer.normalizeCrypto(trimmed);
        }
        return TiingoTsCodeNormalizer.normalizeUsEquity(trimmed);
    }

    private static String stripKnownSuffix(String value) {
        String upper = value.toUpperCase();
        if (upper.endsWith(".US")) {
            return value.substring(0, value.length() - 3);
        }
        if (upper.endsWith(".FX")) {
            return value.substring(0, value.length() - 3);
        }
        if (upper.endsWith(".CRYPTO")) {
            return value.substring(0, value.length() - 7);
        }
        return value;
    }

    private static LocalDate parseDate(Object value) {
        if (value == null) {
            return null;
        }
        String raw = value.toString().trim();
        if (raw.isEmpty()) {
            return null;
        }
        if (raw.matches("\\d{8}")) {
            return LocalDate.parse(raw.substring(0, 4) + "-" + raw.substring(4, 6) + "-" + raw.substring(6, 8));
        }
        return MarketDateMillis.parseIsoDate(raw);
    }

    private static String blankToNull(Object value) {
        if (value == null) {
            return null;
        }
        String raw = value.toString().trim();
        return raw.isEmpty() ? null : raw;
    }
}
