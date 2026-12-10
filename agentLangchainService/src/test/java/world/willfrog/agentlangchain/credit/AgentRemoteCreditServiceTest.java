package world.willfrog.agentlangchain.credit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import world.willfrog.alphafrogmicro.agent.idl.AgentCreditChangeResponse;
import world.willfrog.alphafrogmicro.agent.idl.DebitCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.SettleCreditsRequest;

class AgentRemoteCreditServiceTest {

    @Test
    void emptyUserIdIsInvalidAndLeavesRemainingAtZero() {
        InMemoryRemoteCreditAccount account = new InMemoryRemoteCreditAccount();
        AgentRemoteCreditService service = service(account, 7L);

        assertFail(service.debitCredits(debit("", 5, "k")), "INVALID_ARGUMENT", "参数不合法", 0);
        assertFail(service.settleCredits(settle("", 1, 1, "k")), "INVALID_ARGUMENT", "参数不合法", 0);
        assertFalse(account.hasStoredCredit(7L));
        assertEquals(0, account.receiptCount());
    }

    @Test
    void emptyIdempotencyKeyOrIllegalAmountIsInvalidAndKeepsTheCurrentBalance() {
        InMemoryRemoteCreditAccount account = seeded(7L, 20);
        AgentRemoteCreditService service = service(account, 7L);

        assertFail(service.debitCredits(debit("7", 5, "")), "INVALID_ARGUMENT", "参数不合法", 20);
        assertFail(service.debitCredits(debit("7", 0, "k")), "INVALID_ARGUMENT", "参数不合法", 20);
        assertFail(service.debitCredits(debit("7", -1, "k")), "INVALID_ARGUMENT", "参数不合法", 20);
        assertFail(service.settleCredits(settle("7", -1, 0, "s")), "INVALID_ARGUMENT", "参数不合法", 20);
        assertFail(service.settleCredits(settle("7", 0, -1, "s")), "INVALID_ARGUMENT", "参数不合法", 20);
        assertEquals(20, account.readRemaining(7L));
        assertEquals(0, account.receiptCount());
    }

    @Test
    void illegalAmountForAnUnknownUserIsInvalidBeforeUserLookup() {
        InMemoryRemoteCreditAccount account = new InMemoryRemoteCreditAccount();
        AgentRemoteCreditService service = service(account, 7L);

        assertFail(service.debitCredits(debit("8", -1, "k")), "INVALID_ARGUMENT", "参数不合法", 0);
        assertFail(service.debitCredits(debit("8", 5, "")), "INVALID_ARGUMENT", "参数不合法", 0);
        assertFalse(account.hasStoredCredit(8L));
    }

    @Test
    void unknownUserDoesNotCreateABalanceOrReuseAnotherUsersReceipt() {
        InMemoryRemoteCreditAccount account = seeded(7L, 100);
        AgentRemoteCreditService service = service(account, 7L);
        assertOk(service.debitCredits(debit("7", 10, "shared")), 90);

        assertFail(service.debitCredits(debit("8", 10, "shared")), "USER_NOT_FOUND", "没有这个用户", 0);
        assertFail(service.settleCredits(settle("8", 10, 0, "shared")), "USER_NOT_FOUND", "没有这个用户", 0);
        assertFail(service.debitCredits(debit("abc", 1, "k")), "USER_NOT_FOUND", "没有这个用户", 0);
        assertFail(service.debitCredits(debit(" 7", 1, "k")), "USER_NOT_FOUND", "没有这个用户", 0);
        assertFalse(account.hasStoredCredit(8L));
        assertEquals(90, account.readRemaining(7L));
    }

    @Test
    void existingUserWithoutABalanceRowReadsZeroAndDoesNotCreateARowOnFailure() {
        InMemoryRemoteCreditAccount account = new InMemoryRemoteCreditAccount();
        AgentRemoteCreditService service = service(account, 7L);

        assertFail(service.debitCredits(debit("7", 1, "k")), "INSUFFICIENT_CREDITS", "余额不足", 0);
        assertFalse(account.hasStoredCredit(7L));
        assertEquals(0, account.creditOf(7L));
        assertEquals(0, account.usedOf(7L));
        assertFalse(account.hasReceipt(RemoteCreditCommand.DEBIT, "k"));
    }

    @Test
    void debitDecreasesTheBalanceAndAReplayReturnsTheFirstRemaining() {
        InMemoryRemoteCreditAccount account = seeded(7L, 100);
        AgentRemoteCreditService service = service(account, 7L);

        assertOk(service.debitCredits(debit("7", 30, "k")), 70);
        account.setBalance(7L, 55);
        assertOk(service.debitCredits(debit("7", 30, "k")), 70);
        assertEquals(55, account.readRemaining(7L));
        assertEquals(1, account.receiptCount());
    }

    @Test
    void debitUsesVisibleRemainingAndLeavesUsedUnchanged() {
        InMemoryRemoteCreditAccount account = new InMemoryRemoteCreditAccount();
        account.setVisible(7L, 180, 80);
        AgentRemoteCreditService service = service(account, 7L);

        assertEquals(100, account.readRemaining(7L));
        assertFail(service.debitCredits(debit("7", 101, "too-much")),
                "INSUFFICIENT_CREDITS", "余额不足", 100);
        assertEquals(180, account.creditOf(7L));
        assertEquals(80, account.usedOf(7L));

        assertOk(service.debitCredits(debit("7", 25, "hold")), 75);
        assertEquals(75, account.readRemaining(7L));
        assertEquals(155, account.creditOf(7L));
        assertEquals(80, account.usedOf(7L));

        InMemoryRemoteCreditAccount empty = new InMemoryRemoteCreditAccount();
        assertFail(service(empty, 9L).debitCredits(debit("9", 25, "from-zero")),
                "INSUFFICIENT_CREDITS", "余额不足", 0);
        assertEquals(0, empty.creditOf(9L));
        assertEquals(0, empty.usedOf(9L));
        assertFalse(empty.hasStoredCredit(9L));
    }

    @Test
    void settleRefundAndExtraChargeUseTheSameVisibleRemaining() {
        InMemoryRemoteCreditAccount account = new InMemoryRemoteCreditAccount();
        account.setVisible(7L, 180, 80);
        AgentRemoteCreditService service = service(account, 7L);

        assertOk(service.settleCredits(settle("7", 30, 10, "refund")), 120);
        assertEquals(120, account.readRemaining(7L));
        assertEquals(200, account.creditOf(7L));
        assertEquals(80, account.usedOf(7L));

        assertOk(service.settleCredits(settle("7", 30, 40, "extra")), 110);
        assertEquals(110, account.readRemaining(7L));
        assertEquals(190, account.creditOf(7L));
        assertEquals(80, account.usedOf(7L));

        assertFail(service.settleCredits(settle("7", 0, 111, "too-much")),
                "INSUFFICIENT_CREDITS", "余额不足", 110);
        assertEquals(190, account.creditOf(7L));
        assertEquals(80, account.usedOf(7L));
        assertFalse(account.hasReceipt(RemoteCreditCommand.SETTLE, "too-much"));
    }

    @Test
    void refundThatCannotChangeVisibleRemainingLeavesTheTotalUnchanged() {
        InMemoryRemoteCreditAccount account = new InMemoryRemoteCreditAccount();
        account.setVisible(7L, 50, 80);
        AgentRemoteCreditService service = service(account, 7L);

        assertEquals(0, account.readRemaining(7L));
        assertFail(service.settleCredits(settle("7", 20, 0, "refund")),
                "INVALID_ARGUMENT", "参数不合法", 0);
        assertEquals(50, account.creditOf(7L));
        assertEquals(80, account.usedOf(7L));
        assertFalse(account.hasReceipt(RemoteCreditCommand.SETTLE, "refund"));
    }

    @Test
    void visibleRemainingFollowsTheSameFormulaAsUserCredits() {
        assertEquals(100, VisibleCredit.remaining(180, 80));
        assertEquals(100, VisibleCredit.remaining(new BigDecimal("180.9"), 80));
        assertEquals(0, VisibleCredit.remaining(50, 80));
        assertEquals(0, VisibleCredit.remaining(new BigDecimal("-3.2"), 0));
    }

    @Test
    void whitespaceIdempotencyKeyIsDistinctFromAnEmptyKey() {
        InMemoryRemoteCreditAccount account = seeded(7L, 10);
        AgentRemoteCreditService service = service(account, 7L);

        assertOk(service.debitCredits(debit("7", 1, " ")), 9);
        assertOk(service.debitCredits(debit("7", 1, " ")), 9);
        assertEquals(9, account.readRemaining(7L));
    }

    @Test
    void leadingZerosStillMatchTheDecimalUserId() {
        InMemoryRemoteCreditAccount account = seeded(7L, 10);
        AgentRemoteCreditService service = service(account, 7L);

        assertOk(service.debitCredits(debit("007", 2, "k")), 8);
    }

    @Test
    void sameKeyWithADifferentAmountOrUserConflictsAndKeepsTheBalance() {
        InMemoryRemoteCreditAccount account = seeded(7L, 100);
        account.setBalance(8L, 15);
        AgentRemoteCreditService service = service(account, 7L, 8L);
        assertOk(service.debitCredits(debit("7", 10, "k")), 90);

        assertFail(service.debitCredits(debit("7", 11, "k")),
                "IDEMPOTENCY_CONFLICT", "防重复编号与已成功的记录不一致", 90);
        assertFail(service.debitCredits(debit("8", 10, "k")),
                "IDEMPOTENCY_CONFLICT", "防重复编号与已成功的记录不一致", 15);
        assertEquals(90, account.readRemaining(7L));
        assertEquals(15, account.readRemaining(8L));
        assertOk(service.debitCredits(debit("7", 10, "k")), 90);
    }

    @Test
    void conflictUsesTheBalanceBeforeTheFailedCall() {
        InMemoryRemoteCreditAccount account = seeded(7L, 100);
        AgentRemoteCreditService service = service(account, 7L);
        assertOk(service.debitCredits(debit("7", 10, "k")), 90);
        account.setBalance(7L, 50);

        assertFail(service.debitCredits(debit("7", 11, "k")),
                "IDEMPOTENCY_CONFLICT", "防重复编号与已成功的记录不一致", 50);
        assertEquals(50, account.readRemaining(7L));
    }

    @Test
    void failedDebitDoesNotStoreAReceiptAndCanBeRetried() {
        InMemoryRemoteCreditAccount account = seeded(7L, 3);
        AgentRemoteCreditService service = service(account, 7L);

        assertFail(service.debitCredits(debit("7", 10, "retry")), "INSUFFICIENT_CREDITS", "余额不足", 3);
        assertFalse(account.hasReceipt(RemoteCreditCommand.DEBIT, "retry"));
        assertEquals(3, account.readRemaining(7L));

        account.setBalance(7L, 30);
        assertOk(service.debitCredits(debit("7", 10, "retry")), 20);
        assertOk(service.debitCredits(debit("7", 10, "retry")), 20);
        assertEquals(20, account.readRemaining(7L));
    }

    @Test
    void anInvalidRetryDoesNotReplaceASuccessfulReceipt() {
        InMemoryRemoteCreditAccount account = seeded(7L, 40);
        AgentRemoteCreditService service = service(account, 7L);
        assertOk(service.debitCredits(debit("7", 10, "k")), 30);

        assertFail(service.debitCredits(debit("7", 0, "k")), "INVALID_ARGUMENT", "参数不合法", 30);
        assertOk(service.debitCredits(debit("7", 10, "k")), 30);
        assertEquals(30, account.readRemaining(7L));
    }

    @Test
    void debitAndSettleShareAKeyWithoutConflict() {
        InMemoryRemoteCreditAccount account = seeded(7L, 100);
        AgentRemoteCreditService service = service(account, 7L);

        assertOk(service.debitCredits(debit("7", 40, "task")), 60);
        assertOk(service.settleCredits(settle("7", 40, 25, "task")), 75);
        assertEquals(75, account.readRemaining(7L));
        assertTrue(account.hasReceipt(RemoteCreditCommand.DEBIT, "task"));
        assertTrue(account.hasReceipt(RemoteCreditCommand.SETTLE, "task"));
    }

    @Test
    void settleRefundsChargesExtraOrLeavesTheBalanceUnchanged() {
        InMemoryRemoteCreditAccount account = seeded(7L, 100);
        AgentRemoteCreditService service = service(account, 7L);

        assertOk(service.settleCredits(settle("7", 30, 10, "refund")), 120);
        assertOk(service.settleCredits(settle("7", 30, 40, "extra")), 110);
        assertOk(service.settleCredits(settle("7", 10, 10, "same")), 110);
        assertEquals(110, account.readRemaining(7L));
        assertOk(service.settleCredits(settle("7", 10, 10, "same")), 110);
    }

    @Test
    void settleReplayRequiresBothAmountsToMatch() {
        InMemoryRemoteCreditAccount account = seeded(7L, 100);
        AgentRemoteCreditService service = service(account, 7L);
        assertOk(service.settleCredits(settle("7", 10, 4, "s")), 106);

        assertOk(service.settleCredits(settle("7", 10, 4, "s")), 106);
        assertFail(service.settleCredits(settle("7", 10, 5, "s")),
                "IDEMPOTENCY_CONFLICT", "防重复编号与已成功的记录不一致", 106);
        assertFail(service.settleCredits(settle("7", 9, 4, "s")),
                "IDEMPOTENCY_CONFLICT", "防重复编号与已成功的记录不一致", 106);
        assertEquals(106, account.readRemaining(7L));
    }

    @Test
    void settleRefundCanCreateTheFirstBalanceRow() {
        InMemoryRemoteCreditAccount account = new InMemoryRemoteCreditAccount();
        AgentRemoteCreditService service = service(account, 7L);

        assertOk(service.settleCredits(settle("7", 5, 0, "open")), 5);
        assertEquals(5, account.creditOf(7L));
        assertEquals(0, account.usedOf(7L));
        assertEquals(5, account.readRemaining(7L));
    }

    @Test
    void settleExtraChargeStopsWhenTheDifferenceExceedsTheBalance() {
        InMemoryRemoteCreditAccount account = seeded(7L, 100);
        AgentRemoteCreditService service = service(account, 7L);
        assertOk(service.debitCredits(debit("7", 30, "hold")), 70);

        assertFail(service.settleCredits(settle("7", 30, 101, "close")),
                "INSUFFICIENT_CREDITS", "余额不足", 70);
        assertFalse(account.hasReceipt(RemoteCreditCommand.SETTLE, "close"));
        assertEquals(70, account.readRemaining(7L));

        assertOk(service.settleCredits(settle("7", 30, 100, "close")), 0);
        assertEquals(0, account.readRemaining(7L));
    }

    @Test
    void zeroSettleDeltaSucceedsWithoutChangingTheBalance() {
        InMemoryRemoteCreditAccount account = seeded(7L, 4);
        AgentRemoteCreditService service = service(account, 7L);

        assertOk(service.settleCredits(settle("7", 0, 0, "zero")), 4);
        assertEquals(4, account.readRemaining(7L));
        assertOk(service.settleCredits(settle("7", 0, 0, "zero")), 4);
    }

    @Test
    void boundariesUseTheFullInt32Range() {
        InMemoryRemoteCreditAccount account = seeded(7L, Integer.MAX_VALUE - 1);
        AgentRemoteCreditService service = service(account, 7L);

        assertFail(service.debitCredits(debit("7", Integer.MAX_VALUE, "max")),
                "INSUFFICIENT_CREDITS", "余额不足", Integer.MAX_VALUE - 1);
        account.setBalance(7L, Integer.MAX_VALUE);
        assertOk(service.debitCredits(debit("7", Integer.MAX_VALUE, "max")), 0);

        InMemoryRemoteCreditAccount one = seeded(8L, 1);
        assertOk(service(one, 8L).debitCredits(debit("8", 1, "one")), 0);
    }

    @Test
    void balanceThatCannotFitInInt32IsRejectedWithoutAReceipt() {
        InMemoryRemoteCreditAccount account = seeded(7L, Integer.MAX_VALUE);
        AgentRemoteCreditService service = service(account, 7L);

        assertFail(service.settleCredits(settle("7", Integer.MAX_VALUE, 0, "overflow")),
                "INVALID_ARGUMENT", "参数不合法", Integer.MAX_VALUE);
        assertFalse(account.hasReceipt(RemoteCreditCommand.SETTLE, "overflow"));
        assertEquals(Integer.MAX_VALUE, account.readRemaining(7L));
        assertOk(service.settleCredits(settle("7", 0, 0, "overflow")), Integer.MAX_VALUE);
    }

    @Test
    void userDeletedDuringCommitIsNotFound() {
        RemoteCreditAccount account = new RemoteCreditAccount() {
            @Override
            public int readRemaining(long userId) {
                return 99;
            }

            @Override
            public RemoteCreditResult commit(RemoteCreditCommand command) {
                return new RemoteCreditResult(RemoteCreditResult.Kind.NOT_FOUND, 99);
            }
        };
        AgentRemoteCreditService service = new AgentRemoteCreditService(
                text -> RemoteCreditUserIds.parse(text), account);

        assertFail(service.debitCredits(debit("5", 1, "k")), "USER_NOT_FOUND", "没有这个用户", 0);
    }

    @Test
    void concurrentSameUserDebitChangesTheBalanceOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            InMemoryRemoteCreditAccount account = seeded(7L, 100);
            AgentRemoteCreditService service = service(account, 7L);
            String key = "round-" + round;
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<AgentCreditChangeResponse> first = pool.submit(
                        () -> service.debitCredits(debit("7", 10, key)));
                Future<AgentCreditChangeResponse> second = pool.submit(
                        () -> service.debitCredits(debit("7", 10, key)));
                assertOk(first.get(3, TimeUnit.SECONDS), 90);
                assertOk(second.get(3, TimeUnit.SECONDS), 90);
                assertEquals(90, account.readRemaining(7L));
                assertEquals(1, account.receiptCount());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void concurrentDifferentUsersWithTheSameKeyChangeTheBalanceOnce() throws Exception {
        RacingAccount account = new RacingAccount();
        account.setBalance(1L, 50);
        account.setBalance(2L, 80);
        AgentRemoteCreditService service = service(account, 1L, 2L);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<AgentCreditChangeResponse> first = pool.submit(
                    () -> service.debitCredits(debit("1", 10, "shared")));
            Future<AgentCreditChangeResponse> second = pool.submit(
                    () -> service.debitCredits(debit("2", 10, "shared")));
            AgentCreditChangeResponse left = first.get(3, TimeUnit.SECONDS);
            AgentCreditChangeResponse right = second.get(3, TimeUnit.SECONDS);
            int spent = (50 - account.readRemaining(1L)) + (80 - account.readRemaining(2L));
            assertEquals(10, spent);
            assertEquals(1, account.receiptCount());
            if (left.getSuccess()) {
                assertOk(left, 40);
                assertFail(right, "IDEMPOTENCY_CONFLICT", "防重复编号与已成功的记录不一致", 80);
            } else {
                assertFail(left, "IDEMPOTENCY_CONFLICT", "防重复编号与已成功的记录不一致", 50);
                assertOk(right, 70);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void migrationNamesTheReceiptConstraintAndDoesNotClampTheBalance() throws Exception {
        String sql = Files.readString(Path.of(
                "..", "migrate", "migrations", "upgrades", "v1.5", "034_agent_remote_credit_hold.sql"));
        assertTrue(sql.contains(RemoteCreditUniqueViolation.RECEIPT_CONSTRAINT));
        assertTrue(sql.contains("PRIMARY KEY (operation, idempotency_key)"));
        assertTrue(sql.contains("remaining_credits >= 0"));
        assertTrue(sql.contains("DROP TABLE IF EXISTS alphafrog_agent_remote_credit_balance"));
        assertFalse(sql.contains("CREATE TABLE IF NOT EXISTS alphafrog_agent_remote_credit_balance"));
        assertFalse(sql.contains("GREATEST"));
        assertFalse(sql.contains("BEGIN;"));
        assertFalse(sql.contains("COMMIT;"));

        String mapper = Files.readString(Path.of(
                "src", "main", "java", "world", "willfrog", "agentlangchain", "credit", "RemoteCreditMapper.java"));
        assertTrue(mapper.contains("UPDATE alphafrog_user"));
        assertTrue(mapper.contains("COALESCE(credit, 0)"));
        assertTrue(mapper.contains("totalCreditsConsumed"));
        assertFalse(mapper.contains("GREATEST"));
        assertFalse(mapper.contains("alphafrog_agent_remote_credit_balance"));
    }

    @Test
    void receiptUniqueViolationIsRecognizedOnlyForThatConstraint() {
        SQLException receipt = new SQLException(
                "duplicate key value violates unique constraint \""
                        + RemoteCreditUniqueViolation.RECEIPT_CONSTRAINT + "\"",
                "23505");
        SQLException balance = new SQLException(
                "duplicate key value violates unique constraint \"alphafrog_user_pkey\"",
                "23505");

        assertTrue(RemoteCreditUniqueViolation.isReceiptConflict(new DuplicateKeyException("conflict", receipt)));
        assertFalse(RemoteCreditUniqueViolation.isReceiptConflict(new DuplicateKeyException("conflict", balance)));
        assertFalse(RemoteCreditUniqueViolation.isReceiptConflict(
                new SQLException("duplicate key value violates unique constraint \""
                        + RemoteCreditUniqueViolation.RECEIPT_CONSTRAINT + "\"", "23503")));
    }

    private static InMemoryRemoteCreditAccount seeded(long userId, int remaining) {
        InMemoryRemoteCreditAccount account = new InMemoryRemoteCreditAccount();
        account.setBalance(userId, remaining);
        return account;
    }

    private static AgentRemoteCreditService service(InMemoryRemoteCreditAccount account, long... userIds) {
        Set<Long> users = new HashSet<>();
        for (long userId : userIds) {
            users.add(userId);
        }
        return new AgentRemoteCreditService(
                text -> RemoteCreditUserIds.parse(text).filter(users::contains),
                account);
    }

    private static DebitCreditsRequest debit(String userId, int amount, String key) {
        return DebitCreditsRequest.newBuilder()
                .setUserId(userId)
                .setAmount(amount)
                .setIdempotencyKey(key)
                .build();
    }

    private static SettleCreditsRequest settle(String userId, int charged, int settled, String key) {
        return SettleCreditsRequest.newBuilder()
                .setUserId(userId)
                .setChargedAmount(charged)
                .setSettledAmount(settled)
                .setIdempotencyKey(key)
                .build();
    }

    private static void assertOk(AgentCreditChangeResponse response, int remaining) {
        assertTrue(response.getSuccess(), response.getMessage());
        assertEquals("OK", response.getErrorCode());
        assertEquals("", response.getMessage());
        assertEquals(remaining, response.getRemainingCredits());
    }

    private static void assertFail(AgentCreditChangeResponse response, String code, String message, int remaining) {
        assertFalse(response.getSuccess());
        assertEquals(code, response.getErrorCode());
        assertEquals(message, response.getMessage());
        assertEquals(remaining, response.getRemainingCredits());
    }

    private static final class RacingAccount extends InMemoryRemoteCreditAccount {
        private final CyclicBarrier barrier = new CyclicBarrier(2);

        @Override
        protected void beforeDecision() {
            try {
                barrier.await(3, TimeUnit.SECONDS);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }
    }
}
