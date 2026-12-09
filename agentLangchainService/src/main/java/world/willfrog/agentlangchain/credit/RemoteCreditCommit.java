package world.willfrog.agentlangchain.credit;

/**
 * 在已经确认用户存在、参数也合法之后，决定这次预扣或结算该怎么落账。
 * 成功才会带上要写入的回执。失败的决定不带回执。
 *
 * <p>变动加在积分总额上，已用金额不变。返回的剩余是变动后按总额减已用算出的数字。
 * 算出的剩余和这个公式对不上时，不改总额，也不写回执。</p>
 */
final class RemoteCreditCommit {

    record Snapshot(int credit, int used, boolean creditWritable, Receipt receipt) {

        int remaining() {
            return VisibleCredit.remaining(credit, used);
        }
    }

    record Receipt(
            String operation,
            String idempotencyKey,
            long userId,
            Integer debitAmount,
            Integer chargedAmount,
            Integer settledAmount,
            int remainingCredits) {
    }

    record Plan(
            RemoteCreditResult.Kind kind,
            int remaining,
            boolean adjustCredit,
            int newCredit,
            Receipt receipt) {

        boolean insertReceipt() {
            return receipt != null;
        }
    }

    private RemoteCreditCommit() {
    }

    static Plan plan(Snapshot snapshot, RemoteCreditCommand command) {
        int remaining = snapshot.remaining();
        Receipt existing = snapshot.receipt();
        if (existing != null) {
            if (sameSuccess(existing, command)) {
                return done(RemoteCreditResult.Kind.REPLAY, existing.remainingCredits());
            }
            return done(RemoteCreditResult.Kind.CONFLICT, remaining);
        }
        long next = (long) remaining + balanceDelta(command);
        if (next < 0) {
            return done(RemoteCreditResult.Kind.INSUFFICIENT, remaining);
        }
        if (next > Integer.MAX_VALUE) {
            return done(RemoteCreditResult.Kind.UNREPRESENTABLE, remaining);
        }
        int newRemaining = (int) next;
        if (newRemaining == remaining) {
            return applied(command, snapshot, newRemaining, snapshot.credit());
        }
        if (!snapshot.creditWritable()) {
            return done(RemoteCreditResult.Kind.UNREPRESENTABLE, remaining);
        }
        long newCredit = (long) snapshot.credit() + (next - remaining);
        if (newCredit > Integer.MAX_VALUE || newCredit < Integer.MIN_VALUE) {
            return done(RemoteCreditResult.Kind.UNREPRESENTABLE, remaining);
        }
        if (VisibleCredit.remaining((int) newCredit, snapshot.used()) != newRemaining) {
            return done(RemoteCreditResult.Kind.UNREPRESENTABLE, remaining);
        }
        return applied(command, snapshot, newRemaining, (int) newCredit);
    }

    /**
     * 预扣使剩余减少金额。结算时，实际消耗减去已占用金额为负表示退回，为正表示补扣，为零表示剩余不变。
     * 这里返回剩余本身的增减：退回为正，补扣为负。
     */
    static long balanceDelta(RemoteCreditCommand command) {
        if (RemoteCreditCommand.DEBIT.equals(command.operation())) {
            return -(long) command.debitAmount();
        }
        return (long) command.chargedAmount() - command.settledAmount();
    }

    private static Plan applied(RemoteCreditCommand command, Snapshot snapshot, int newRemaining, int newCredit) {
        return new Plan(
                RemoteCreditResult.Kind.APPLIED,
                newRemaining,
                newCredit != snapshot.credit(),
                newCredit,
                receiptOf(command, newRemaining));
    }

    private static Plan done(RemoteCreditResult.Kind kind, int remaining) {
        return new Plan(kind, remaining, false, 0, null);
    }

    private static boolean sameSuccess(Receipt existing, RemoteCreditCommand command) {
        if (existing.userId() != command.userId()) {
            return false;
        }
        if (RemoteCreditCommand.DEBIT.equals(command.operation())) {
            return existing.debitAmount() != null && existing.debitAmount() == command.debitAmount();
        }
        return existing.chargedAmount() != null
                && existing.settledAmount() != null
                && existing.chargedAmount() == command.chargedAmount()
                && existing.settledAmount() == command.settledAmount();
    }

    private static Receipt receiptOf(RemoteCreditCommand command, int remaining) {
        if (RemoteCreditCommand.DEBIT.equals(command.operation())) {
            return new Receipt(
                    command.operation(),
                    command.idempotencyKey(),
                    command.userId(),
                    command.debitAmount(),
                    null,
                    null,
                    remaining);
        }
        return new Receipt(
                command.operation(),
                command.idempotencyKey(),
                command.userId(),
                null,
                command.chargedAmount(),
                command.settledAmount(),
                remaining);
    }
}
