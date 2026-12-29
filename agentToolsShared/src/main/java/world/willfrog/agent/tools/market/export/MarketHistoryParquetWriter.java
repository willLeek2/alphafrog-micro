package world.willfrog.agent.tools.market.export;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

class MarketHistoryParquetWriter {

    static final int QUERY_TIMEOUT_SECONDS = 120;
    static final int FETCH_SIZE = 5000;
    static final long ESTIMATED_BYTES_PER_ROW = 256L;

    record WriteResult(int rowCount, List<String> columns) {
    }

    long estimateBytes(DataSource dataSource, String sql) throws SQLException {
        String countSql = "SELECT COUNT(*) FROM (" + sql + ") AS export_estimate";
        try (Connection postgres = dataSource.getConnection()) {
            boolean originalAutoCommit = postgres.getAutoCommit();
            try {
                postgres.setReadOnly(true);
                postgres.setAutoCommit(false);
                try (Statement query = postgres.createStatement()) {
                    query.execute("SET LOCAL statement_timeout = '" + QUERY_TIMEOUT_SECONDS + "s'");
                    query.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                    try (ResultSet resultSet = query.executeQuery(countSql)) {
                        long rows = resultSet.next() ? resultSet.getLong(1) : 0L;
                        postgres.commit();
                        return rows * ESTIMATED_BYTES_PER_ROW;
                    }
                }
            } catch (SQLException failure) {
                rollbackQuietly(postgres);
                throw failure;
            } finally {
                try {
                    postgres.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // 归还连接前尽力恢复自动提交
                }
            }
        }
    }

    List<String> queryYmdColumn(DataSource dataSource, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection postgres = dataSource.getConnection()) {
            boolean originalAutoCommit = postgres.getAutoCommit();
            try {
                postgres.setReadOnly(true);
                postgres.setAutoCommit(false);
                try (Statement query = postgres.createStatement()) {
                    query.execute("SET LOCAL statement_timeout = '" + QUERY_TIMEOUT_SECONDS + "s'");
                    query.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                    query.setFetchSize(FETCH_SIZE);
                    try (ResultSet resultSet = query.executeQuery(sql)) {
                        while (resultSet.next()) {
                            String value = resultSet.getString(1);
                            if (value != null && !value.isBlank()) {
                                values.add(value);
                            }
                        }
                        postgres.commit();
                        return values;
                    }
                }
            } catch (SQLException failure) {
                rollbackQuietly(postgres);
                throw failure;
            } finally {
                try {
                    postgres.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // 归还连接前尽力恢复自动提交
                }
            }
        }
    }

    WriteResult write(DataSource dataSource, String sql, Path parquetFile) throws SQLException {
        Path tmp = Path.of(parquetFile.toAbsolutePath() + ".tmp");
        try (Connection postgres = dataSource.getConnection()) {
            boolean originalAutoCommit = postgres.getAutoCommit();
            try {
                postgres.setReadOnly(true);
                postgres.setAutoCommit(false);
                try (Statement query = postgres.createStatement()) {
                    query.execute("SET LOCAL statement_timeout = '" + QUERY_TIMEOUT_SECONDS + "s'");
                    query.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                    query.setFetchSize(FETCH_SIZE);
                    try (ResultSet resultSet = query.executeQuery(sql)) {
                        WriteResult result = copyToTmp(resultSet, tmp);
                        postgres.commit();
                        return result;
                    }
                }
            } catch (SQLException failure) {
                rollbackQuietly(postgres);
                deleteQuietly(tmp);
                throw failure;
            } catch (Exception failure) {
                rollbackQuietly(postgres);
                deleteQuietly(tmp);
                throw new SQLException(failure);
            } finally {
                try {
                    postgres.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // 归还连接前尽力恢复自动提交
                }
            }
        }
    }

    private static WriteResult copyToTmp(ResultSet resultSet, Path tmp) throws Exception {
        ResultSetMetaData meta = resultSet.getMetaData();
        int columnCount = meta.getColumnCount();
        List<String> columns = new ArrayList<>(columnCount);
        StringBuilder create = new StringBuilder("CREATE TABLE export (");
        for (int i = 1; i <= columnCount; i++) {
            String name = meta.getColumnLabel(i);
            columns.add(name);
            if (i > 1) {
                create.append(", ");
            }
            create.append('"').append(name.replace("\"", "\"\"")).append("\" ").append(duckType(meta.getColumnTypeName(i)));
        }
        create.append(")");
        Files.createDirectories(tmp.getParent());
        Files.deleteIfExists(tmp);
        try (Connection duck = DriverManager.getConnection("jdbc:duckdb:");
             Statement duckStatement = duck.createStatement()) {
            duckStatement.execute(create.toString());
            int rows = 0;
            String insert = insertSql(columns);
            try (PreparedStatement insertStatement = duck.prepareStatement(insert)) {
                while (resultSet.next()) {
                    for (int i = 1; i <= columnCount; i++) {
                        insertStatement.setObject(i, resultSet.getObject(i));
                    }
                    insertStatement.addBatch();
                    rows++;
                    if (rows % FETCH_SIZE == 0) {
                        insertStatement.executeBatch();
                    }
                }
                insertStatement.executeBatch();
            }
            String escaped = tmp.toAbsolutePath().toString().replace("'", "''");
            duckStatement.execute("COPY export TO '" + escaped + "' (FORMAT PARQUET)");
            return new WriteResult(rows, List.copyOf(columns));
        }
    }

    static Path tmpPath(Path parquetFile) {
        return Path.of(parquetFile.toAbsolutePath() + ".tmp");
    }

    static void promoteTmp(Path tmp, Path parquetFile) throws java.io.IOException {
        moveTmp(tmp, parquetFile);
    }

    private static void moveTmp(Path tmp, Path parquetFile) throws java.io.IOException {
        try {
            Files.move(tmp, parquetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(tmp, parquetFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // 失败路径只回滚当前只读事务
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (Exception ignored) {
            // 临时文件清理失败不覆盖主异常
        }
    }

    private static String insertSql(List<String> columns) {
        StringBuilder sql = new StringBuilder("INSERT INTO export VALUES (");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
        }
        return sql.append(")").toString();
    }

    private static String duckType(String postgresType) {
        if (postgresType == null) {
            return "VARCHAR";
        }
        String type = postgresType.toLowerCase();
        if (type.contains("int")) {
            return "BIGINT";
        }
        if (type.contains("float") || type.contains("double") || type.contains("numeric") || type.contains("decimal")) {
            return "DOUBLE";
        }
        if (type.contains("bool")) {
            return "BOOLEAN";
        }
        if (type.contains("timestamp") || type.contains("date")) {
            return "TIMESTAMP";
        }
        return "VARCHAR";
    }
}
