package world.willfrog.alphafrogmicro.common.datasource;

/**
 * 核对行情只读连接是 PostgreSQL URL，并且主机、库名非空。库名由 URL 决定。
 */
public final class MarketReadConnectionTarget {

    public static final String JDBC_PREFIX = "jdbc:postgresql://";

    private MarketReadConnectionTarget() {
    }

    public static void verify(String jdbcUrl) {
        Parsed parsed = parse(jdbcUrl);
        if (parsed.host().isEmpty()) {
            throw new IllegalStateException("market-read jdbc url host must not be empty");
        }
        if (parsed.database().isEmpty()) {
            throw new IllegalStateException("market-read jdbc url database name must not be empty");
        }
    }

    public static Parsed parse(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException("market-read jdbc url is required");
        }
        String trimmed = jdbcUrl.trim();
        if (!trimmed.regionMatches(true, 0, JDBC_PREFIX, 0, JDBC_PREFIX.length())) {
            throw new IllegalStateException("market-read jdbc url must start with " + JDBC_PREFIX);
        }
        String rest = trimmed.substring(JDBC_PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash < 0) {
            throw new IllegalStateException("market-read jdbc url must include a database name");
        }
        String hostPort = rest.substring(0, slash);
        String dbAndQuery = rest.substring(slash + 1);
        if (dbAndQuery.isEmpty()) {
            throw new IllegalStateException("market-read jdbc url must include a database name");
        }
        int queryAt = indexOfQuery(dbAndQuery);
        String database = queryAt < 0 ? dbAndQuery : dbAndQuery.substring(0, queryAt);
        if (database.isEmpty() || database.contains("/")) {
            throw new IllegalStateException("market-read jdbc url database name is invalid: " + database);
        }
        String host = extractHost(hostPort);
        return new Parsed(host, database, trimmed);
    }

    private static int indexOfQuery(String dbAndQuery) {
        int q = dbAndQuery.indexOf('?');
        int s = dbAndQuery.indexOf(';');
        if (q < 0) {
            return s;
        }
        if (s < 0) {
            return q;
        }
        return Math.min(q, s);
    }

    private static String extractHost(String hostPort) {
        String value = hostPort;
        int at = value.lastIndexOf('@');
        if (at >= 0) {
            value = value.substring(at + 1);
        }
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            if (end < 0) {
                throw new IllegalStateException("market-read jdbc url has invalid IPv6 host");
            }
            return value.substring(1, end);
        }
        int colon = value.lastIndexOf(':');
        if (colon >= 0) {
            return value.substring(0, colon);
        }
        return value;
    }

    public record Parsed(String host, String database, String jdbcUrl) {
    }
}
