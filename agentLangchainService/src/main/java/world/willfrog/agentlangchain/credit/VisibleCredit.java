package world.willfrog.agentlangchain.credit;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 用户看到的剩余积分。
 *
 * <p>总额取自 {@code alphafrog_user.credit}，空值按 0，小数向 0 取整，负数按 0。
 * 已用金额是已完成运行里统计出来的非负整数。剩余是总额减去已用，小于 0 时按 0。
 * 这与 {@code AgentCreditService.getUserCredits} 的计算相同。</p>
 */
final class VisibleCredit {

    private VisibleCredit() {
    }

    static int remaining(int credit, int used) {
        int total = Math.max(0, credit);
        int consumed = Math.max(0, used);
        return Math.max(0, total - consumed);
    }

    static int remaining(BigDecimal credit, int used) {
        return remaining(total(credit), used);
    }

    static int total(BigDecimal credit) {
        if (credit == null) {
            return 0;
        }
        return Math.max(0, credit.intValue());
    }

    static boolean truncationFits(BigDecimal credit) {
        if (credit == null) {
            return true;
        }
        try {
            credit.setScale(0, RoundingMode.DOWN).intValueExact();
            return true;
        } catch (ArithmeticException ex) {
            return false;
        }
    }

    static int truncatedInt(BigDecimal credit) {
        if (credit == null) {
            return 0;
        }
        return credit.setScale(0, RoundingMode.DOWN).intValueExact();
    }
}
