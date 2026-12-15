package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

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
        return tsCode.equalsIgnoreCase(candidateTsCode)
                || tsCode.equalsIgnoreCase(candidateTsCode.replace(".US", ""))
                || candidateTsCode.equalsIgnoreCase(tsCode + ".US");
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
