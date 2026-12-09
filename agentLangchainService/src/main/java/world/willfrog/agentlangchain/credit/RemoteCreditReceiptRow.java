package world.willfrog.agentlangchain.credit;

import lombok.Getter;
import lombok.Setter;

/** 成功记录的一行。预扣只填 debitAmount，结算只填两笔金额。 */
@Getter
@Setter
public class RemoteCreditReceiptRow {

    private String operation;
    private String idempotencyKey;
    private long userId;
    private Integer debitAmount;
    private Integer chargedAmount;
    private Integer settledAmount;
    private int remainingCredits;
}
