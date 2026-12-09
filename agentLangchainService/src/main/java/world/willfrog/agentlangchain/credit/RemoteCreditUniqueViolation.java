package world.willfrog.agentlangchain.credit;

import java.sql.SQLException;

/** 识别成功记录唯一约束冲突。其他唯一约束不算这一类。 */
final class RemoteCreditUniqueViolation {

    static final String RECEIPT_CONSTRAINT = "alphafrog_agent_remote_credit_receipt_pk";

    private RemoteCreditUniqueViolation() {
    }

    static boolean isReceiptConflict(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                String message = sql.getMessage();
                if (message != null && message.contains(RECEIPT_CONSTRAINT)) {
                    return true;
                }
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
