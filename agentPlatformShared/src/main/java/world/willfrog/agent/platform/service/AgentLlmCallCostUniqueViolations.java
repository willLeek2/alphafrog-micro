package world.willfrog.agent.platform.service;

import java.sql.SQLException;

/**
 * 识别成本表与单价表的唯一约束冲突。按 SQLState {@code 23505} 与约束名判断。
 */
final class AgentLlmCallCostUniqueViolations {

    static final String RUN_TRACE = "uq_agent_llm_call_cost_run_trace";
    static final String RUN_REQUEST = "uq_agent_llm_call_cost_run_request";
    static final String PRICE_VERSION = "uq_agent_model_price_model_version";
    static final String PRICE_EFFECTIVE = "uq_agent_model_price_model_effective";

    private AgentLlmCallCostUniqueViolations() {
    }

    static boolean isRunTraceConflict(Throwable error) {
        return isUniqueViolation(error, RUN_TRACE);
    }

    static boolean isRequestConflict(Throwable error) {
        return isUniqueViolation(error, RUN_REQUEST);
    }

    static boolean isPriceVersionConflict(Throwable error) {
        return isUniqueViolation(error, PRICE_VERSION);
    }

    static boolean isPriceEffectiveConflict(Throwable error) {
        return isUniqueViolation(error, PRICE_EFFECTIVE);
    }

    static boolean isUniqueViolation(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("23505")
                    || message.toLowerCase().contains("duplicate key")
                    || message.contains("unique constraint"))) {
                return true;
            }
            Throwable next = current.getCause();
            if (next == current) {
                break;
            }
            current = next;
        }
        return false;
    }

    static boolean isUniqueViolation(Throwable error, String constraintName) {
        if (constraintName == null || constraintName.isBlank()) {
            return isUniqueViolation(error);
        }
        Throwable current = error;
        while (current != null) {
            boolean uniqueState = current instanceof SQLException sql && "23505".equals(sql.getSQLState());
            String message = current.getMessage();
            boolean mentionsConstraint = message != null && message.contains(constraintName);
            if (mentionsConstraint && (uniqueState || isUniqueViolation(current))) {
                return true;
            }
            if (mentionsConstraint) {
                return true;
            }
            Throwable next = current.getCause();
            if (next == current) {
                break;
            }
            current = next;
        }
        return false;
    }
}
