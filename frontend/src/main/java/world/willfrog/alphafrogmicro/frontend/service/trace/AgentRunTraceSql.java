package world.willfrog.alphafrogmicro.frontend.service.trace;

import java.sql.SQLException;

final class AgentRunTraceSql {

    private AgentRunTraceSql() {
    }

    static AgentRunTraceQueryException map(SQLException error) {
        for (Throwable cursor = error; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof SQLException sql) {
                String state = sql.getSQLState();
                if ("42501".equals(state) || "57014".equals(state)) {
                    return AgentRunTraceQueryException.readUnavailable("运行轨迹只读查询暂时不可用，请缩小分页范围或稍后重试");
                }
            }
        }
        return AgentRunTraceQueryException.internal("运行轨迹查询失败");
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
