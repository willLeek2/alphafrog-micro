package world.willfrog.agentlangchain.credit;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存里的积分总额、已用金额和成功记录。
 * 剩余按总额减去已用计算。提交时已用金额不变。
 * 先按用户串行，改总额后再写入成功记录；记录键冲突时把本次总额变化撤回去。
 */
class InMemoryRemoteCreditAccount implements RemoteCreditAccount {

    private final ConcurrentHashMap<Long, Holding> holdings = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ReceiptKey, RemoteCreditCommit.Receipt> receipts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Object> locks = new ConcurrentHashMap<>();

    void setBalance(long userId, int credit) {
        setVisible(userId, credit, 0);
    }

    void setVisible(long userId, int credit, int used) {
        if (credit < 0 || used < 0) {
            throw new IllegalArgumentException("总额和已用金额不能为负");
        }
        synchronized (lock(userId)) {
            holdings.put(userId, new Holding(credit, used));
        }
    }

    int creditOf(long userId) {
        synchronized (lock(userId)) {
            Holding holding = holdings.get(userId);
            return holding == null ? 0 : holding.credit();
        }
    }

    int usedOf(long userId) {
        synchronized (lock(userId)) {
            Holding holding = holdings.get(userId);
            return holding == null ? 0 : holding.used();
        }
    }

    boolean hasStoredCredit(long userId) {
        synchronized (lock(userId)) {
            return holdings.containsKey(userId);
        }
    }

    boolean hasReceipt(String operation, String idempotencyKey) {
        return receipts.containsKey(new ReceiptKey(operation, idempotencyKey));
    }

    int receiptCount() {
        return receipts.size();
    }

    @Override
    public int readRemaining(long userId) {
        synchronized (lock(userId)) {
            return current(userId);
        }
    }

    @Override
    public RemoteCreditResult commit(RemoteCreditCommand command) {
        synchronized (lock(command.userId())) {
            beforeDecision();
            Holding previous = holdings.get(command.userId());
            int credit = previous == null ? 0 : previous.credit();
            int used = previous == null ? 0 : previous.used();
            RemoteCreditCommit.Snapshot snapshot = new RemoteCreditCommit.Snapshot(
                    credit, used, true, receipts.get(key(command)));
            RemoteCreditCommit.Plan plan = RemoteCreditCommit.plan(snapshot, command);
            if (!plan.insertReceipt()) {
                return RemoteCreditResult.of(plan);
            }
            if (plan.adjustCredit()) {
                holdings.put(command.userId(), new Holding(plan.newCredit(), used));
            }
            RemoteCreditCommit.Receipt raced = receipts.putIfAbsent(key(command), plan.receipt());
            if (raced == null) {
                return RemoteCreditResult.of(plan);
            }
            if (plan.adjustCredit()) {
                if (previous == null) {
                    holdings.remove(command.userId());
                } else {
                    holdings.put(command.userId(), previous);
                }
            }
            RemoteCreditCommit.Plan recovered = RemoteCreditCommit.plan(
                    new RemoteCreditCommit.Snapshot(credit, used, true, raced),
                    command);
            if (recovered.insertReceipt()) {
                throw new IllegalStateException("防重复记录冲突之后仍然准备写入");
            }
            return RemoteCreditResult.of(recovered);
        }
    }

    /** 测试可以在读取总额和成功记录前停下，让两个用户同时开始这次提交。 */
    protected void beforeDecision() {
    }

    private int current(long userId) {
        Holding holding = holdings.get(userId);
        if (holding == null) {
            return VisibleCredit.remaining(0, 0);
        }
        return VisibleCredit.remaining(holding.credit(), holding.used());
    }

    private Object lock(long userId) {
        return locks.computeIfAbsent(userId, ignored -> new Object());
    }

    private static ReceiptKey key(RemoteCreditCommand command) {
        return new ReceiptKey(command.operation(), command.idempotencyKey());
    }

    private record Holding(int credit, int used) {
    }

    private record ReceiptKey(String operation, String idempotencyKey) {
    }
}
