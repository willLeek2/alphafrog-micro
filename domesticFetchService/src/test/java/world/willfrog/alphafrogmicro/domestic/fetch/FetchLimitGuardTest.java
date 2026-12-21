package world.willfrog.alphafrogmicro.domestic.fetch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FetchLimitGuardTest {

    @AfterEach
    void tearDown() {
        FetchTaskContext.clear();
        Thread.interrupted();
    }

    private FetchTaskContext bind(FetchTaskLimits limits, FetchTaskContext.CancelFlagReader reader) {
        FetchTaskContext ctx = new FetchTaskContext("task-1", "index_quote", "attempt-1", 1, "job-1",
                limits, reader);
        FetchTaskContext.set(ctx);
        return ctx;
    }

    @Test
    void noContextAllowsEverythingUnchanged() {
        assertFalse(FetchLimitGuard.hasContext());
        assertDoesNotThrow(FetchLimitGuard::checkpoint);
        FetchLimitGuard.checkBeforeRequest();
        FetchLimitGuard.addItems(10_000_000L);
        FetchLimitGuard.checkResponseBytes(10_000_000L);
        assertFalse(FetchLimitGuard.acquirePermit());
        assertEquals(-1L, FetchLimitGuard.responseByteLimit());
        assertEquals(45, FetchLimitGuard.readTimeoutSeconds(45));
        assertDoesNotThrow(FetchLimitGuard::recheckCancelNow);
        assertTrue(FetchLimitGuard.sleepMillis(1));
    }

    @Test
    void maxPagesLimitThrowsWithActualAndLimit() {
        bind(FetchTestSupport.limits(60, 2, 100, 2, 1024, 8000), null);
        FetchLimitGuard.checkBeforeRequest();
        FetchLimitGuard.checkBeforeRequest();
        LimitExceededException e = assertThrows(LimitExceededException.class, FetchLimitGuard::checkBeforeRequest);
        assertEquals(LimitExceededException.MAX_PAGES, e.getLimitName());
        assertEquals(3, e.getActualValue());
        assertEquals(2, e.getLimitValue());
    }

    @Test
    void maxItemsLimitThrowsWhenAccumulatedExceeds() {
        bind(FetchTestSupport.limits(60, 100, 7, 2, 1024, 8000), null);
        FetchLimitGuard.addItems(5);
        LimitExceededException e = assertThrows(LimitExceededException.class, () -> FetchLimitGuard.addItems(3));
        assertEquals(LimitExceededException.MAX_ITEMS, e.getLimitName());
        assertEquals(8, e.getActualValue());
        assertEquals(7, e.getLimitValue());
    }

    @Test
    void recordFinalItemsUsesMaxAndChecksLimit() {
        bind(FetchTestSupport.limits(60, 100, 10, 2, 1024, 8000), null);
        FetchLimitGuard.addItems(4);
        FetchLimitGuard.recordFinalItems(6);
        assertEquals(6, FetchTaskContext.current().getItems());
        LimitExceededException e = assertThrows(LimitExceededException.class,
                () -> FetchLimitGuard.recordFinalItems(11));
        assertEquals(LimitExceededException.MAX_ITEMS, e.getLimitName());
        assertEquals(11, e.getActualValue());
    }

    @Test
    void maxRuntimeLimitThrowsOnCheckpoint() {
        FetchTaskContext ctx = bind(FetchTestSupport.limits(1, 100, 100, 2, 1024, 8000), null);
        ctx.shiftStartForTest(2500);
        LimitExceededException e = assertThrows(LimitExceededException.class, FetchLimitGuard::checkpoint);
        assertEquals(LimitExceededException.MAX_RUNTIME_SECONDS, e.getLimitName());
        assertEquals(1, e.getLimitValue());
        assertTrue(e.getActualValue() >= 3);
    }

    @Test
    void gracefulCancelFlagThrowsNotForced() {
        bind(FetchTestSupport.limits(60, 100, 100, 2, 1024, 8000), () -> "GRACEFUL");
        TaskCancelledException e = assertThrows(TaskCancelledException.class, FetchLimitGuard::checkpoint);
        assertFalse(e.isForced());
    }

    @Test
    void forceCancelFlagThrowsForced() {
        bind(FetchTestSupport.limits(60, 100, 100, 2, 1024, 8000), () -> "FORCE");
        TaskCancelledException e = assertThrows(TaskCancelledException.class, FetchLimitGuard::checkpoint);
        assertTrue(e.isForced());
    }

    @Test
    void bareThreadInterruptThrowsForcedCancel() {
        bind(FetchTestSupport.limits(60, 100, 100, 2, 1024, 8000), null);
        Thread.currentThread().interrupt();
        TaskCancelledException e = assertThrows(TaskCancelledException.class, FetchLimitGuard::checkpoint);
        assertTrue(e.isForced());
    }

    @Test
    void responseByteLimitAndTimeoutMinRuntime() {
        FetchTaskContext ctx = bind(FetchTestSupport.limits(10, 100, 100, 2, 100, 8000), null);
        assertEquals(100L, FetchLimitGuard.responseByteLimit());
        FetchLimitGuard.checkResponseBytes(100);
        LimitExceededException e = assertThrows(LimitExceededException.class,
                () -> FetchLimitGuard.checkResponseBytes(101));
        assertEquals(LimitExceededException.MAX_RESPONSE_BYTES, e.getLimitName());
        assertEquals(101, e.getActualValue());
        assertEquals(100, e.getLimitValue());
        assertEquals(10, FetchLimitGuard.readTimeoutSeconds(1800));
        ctx.shiftStartForTest(7000);
        assertEquals(3, FetchLimitGuard.readTimeoutSeconds(1800));
        ctx.shiftStartForTest(5000);
        LimitExceededException runtime = assertThrows(LimitExceededException.class,
                () -> FetchLimitGuard.readTimeoutSeconds(1800));
        assertEquals(LimitExceededException.MAX_RUNTIME_SECONDS, runtime.getLimitName());
    }

    @Test
    void requestPermitAndRelease() {
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 100, 100, 1, 1024, 8000), null);
        int before = ctx.getRequestSemaphore().availablePermits();
        boolean held = FetchLimitGuard.acquirePermit();
        assertTrue(held);
        assertEquals(before - 1, ctx.getRequestSemaphore().availablePermits());
        FetchLimitGuard.releasePermit(held);
        assertEquals(before, ctx.getRequestSemaphore().availablePermits());
        FetchLimitGuard.releasePermit(false);
        assertEquals(before, ctx.getRequestSemaphore().availablePermits());
    }

    @Test
    void acquirePermitThrowsWhenRuntimeAlreadyExceeded() {
        FetchTaskContext ctx = bind(FetchTestSupport.limits(1, 100, 100, 1, 1024, 8000), null);
        ctx.shiftStartForTest(2000);
        assertThrows(LimitExceededException.class, FetchLimitGuard::acquirePermit);
    }

    @Test
    void leaseLostIsDistinctFromAdminCancel() {
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 100, 100, 1, 1024, 8000), null);
        ctx.markLeaseLost("lease lost or taken over");
        assertTrue(ctx.isLeaseLost());
        assertTrue(ctx.isCancelRequested());
        assertTrue(ctx.isForceCancel());
        assertThrows(TaskCancelledException.class, FetchLimitGuard::checkpoint);
    }
}
