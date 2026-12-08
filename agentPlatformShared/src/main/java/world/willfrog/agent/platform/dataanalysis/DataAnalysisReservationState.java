package world.willfrog.agent.platform.dataanalysis;

/**
 * 资源档位凭证的状态。新证明只会经历「准备中 → 已绑定任务 → 终态已确认」；
 * 「待过户」与「已释放」两个值只在 V1.5 需求 02 之前写入的旧证明里出现，保留下来是为了旧证明仍可读。
 */
public enum DataAnalysisReservationState {
    PREPARING,
    TASK_ATTACHED,
    PENDING_TRANSFERRED,
    TERMINAL_CONFIRMED,
    RELEASED;

    public boolean canTransitionTo(DataAnalysisReservationState next) {
        if (next == null) {
            return false;
        }
        return switch (this) {
            case PREPARING -> next == TASK_ATTACHED || next == RELEASED;
            case TASK_ATTACHED -> next == PENDING_TRANSFERRED
                    || next == TERMINAL_CONFIRMED;
            case PENDING_TRANSFERRED -> next == TERMINAL_CONFIRMED;
            case TERMINAL_CONFIRMED -> next == RELEASED;
            case RELEASED -> false;
        };
    }
}
