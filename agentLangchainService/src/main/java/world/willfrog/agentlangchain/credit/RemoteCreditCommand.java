package world.willfrog.agentlangchain.credit;

record RemoteCreditCommand(
        String operation,
        long userId,
        String idempotencyKey,
        int debitAmount,
        int chargedAmount,
        int settledAmount) {

    static final String DEBIT = "DEBIT";
    static final String SETTLE = "SETTLE";
}
