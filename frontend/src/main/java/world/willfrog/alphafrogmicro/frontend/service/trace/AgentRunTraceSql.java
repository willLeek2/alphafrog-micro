package world.willfrog.alphafrogmicro.frontend.service.trace;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

final class AgentRunTraceSql {

    private AgentRunTraceSql() {
    }

    static AgentRunTraceQueryException map(SQLException error) {
        for (Throwable cursor = error; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof SQLException sql) {
                if (isPermissionOrTimeout(sql) || isConnectionUnavailable(sql)) {
                    return AgentRunTraceQueryException.readUnavailable(
                            "运行轨迹只读查询暂时不可用，请缩小分页范围或稍后重试");
                }
            }
        }
        return AgentRunTraceQueryException.internal("运行轨迹查询失败");
    }

    static boolean isPermissionOrTimeout(SQLException sql) {
        String state = sql.getSQLState();
        return "42501".equals(state) || "57014".equals(state);
    }

    static boolean isConnectionUnavailable(SQLException sql) {
        if (sql instanceof SQLTransientConnectionException) {
            return true;
        }
        String state = sql.getSQLState();
        if (state == null || state.isEmpty()) {
            return false;
        }
        return state.startsWith("08") || "28000".equals(state) || "28P01".equals(state);
    }

    static AgentRunTraceQueryException mapThrowable(Throwable error) {
        if (error instanceof AgentRunTraceQueryException query) {
            return query;
        }
        for (Throwable cursor = error; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof SQLException sql) {
                return map(sql);
            }
        }
        return AgentRunTraceQueryException.internal("运行轨迹查询失败");
    }
}
