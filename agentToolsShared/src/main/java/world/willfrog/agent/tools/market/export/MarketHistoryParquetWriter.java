package world.willfrog.agent.tools.market.export;

import java.nio.file.Path;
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

    record WriteResult(int rowCount, List<String> columns) {
    }

    WriteResult write(DataSource dataSource, String sql, Path parquetFile) throws SQLException {
        try (Connection postgres = dataSource.getConnection();
             Statement query = postgres.createStatement();
             ResultSet resultSet = query.executeQuery(sql);
             Connection duck = DriverManager.getConnection("jdbc:duckdb:")) {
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
            try (Statement duckStatement = duck.createStatement()) {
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
                        if (rows % 1000 == 0) {
                            insertStatement.executeBatch();
                        }
                    }
                    insertStatement.executeBatch();
                }
                String escaped = parquetFile.toAbsolutePath().toString().replace("'", "''");
                duckStatement.execute("COPY export TO '" + escaped + "' (FORMAT PARQUET)");
                return new WriteResult(rows, List.copyOf(columns));
            }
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
