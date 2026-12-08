package world.willfrog.agent.platform.dataanalysis;

import java.time.Instant;

/**
 * 一次沙箱调用的资源档位凭证：档位判定（资源档与 unit 数）、外部身份，以及它后来绑定的后台任务。
 *
 * <p>V1.5 需求 02 删除了 Java 侧的容量准入账本之后，这个记录不再代表「占住了一份名额」，
 * 排队与并发上限都由 Python 沙箱服务自己负责；它只作为随派发证明持久化的值：派发时是「准备中」，
 * 任务编号证实后转为「已绑定任务」，收尾时转为「终态已确认」并随终态信封记录用量。</p>
 */
public record DataAnalysisReservation(
        String reservationId,
        DataAnalysisOperationIdentity identity,
        DataAnalysisResourceClass resourceClass,
        int capacityUnits,
        DataAnalysisReservationState state,
        String taskId,
        Instant acquiredAt) {

    public DataAnalysisReservation {
        reservationId = DataAnalysisContractSupport.requireText(reservationId, "reservationId");
        if (identity == null) {
            throw new IllegalArgumentException("identity must not be null");
        }
        if (!identity.reservationId().equals(reservationId)) {
            throw new IllegalArgumentException("reservationId must match identity reservationId");
        }
        if (resourceClass == null) {
            throw new IllegalArgumentException("resourceClass must not be null");
        }
        if (capacityUnits <= 0) {
            throw new IllegalArgumentException("capacityUnits must be positive");
        }
        if (state == null) {
            throw new IllegalArgumentException("state must not be null");
        }
        if (acquiredAt == null) {
            throw new IllegalArgumentException("acquiredAt must not be null");
        }
        taskId = taskId == null || taskId.isBlank() ? null : taskId.trim();
        if (state == DataAnalysisReservationState.PREPARING && taskId != null) {
            throw new IllegalArgumentException("taskId must be absent for preparing reservations");
        }
        if (state != DataAnalysisReservationState.PREPARING
                && state != DataAnalysisReservationState.RELEASED
                && taskId == null) {
            throw new IllegalArgumentException("taskId is required after task attachment");
        }
    }

    public String operationId() {
        return identity.operationId();
    }
}
