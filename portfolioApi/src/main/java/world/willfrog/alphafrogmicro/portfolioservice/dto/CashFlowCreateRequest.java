package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 新增资金。这一版只接受入金（CASH_IN），出金与两仓调拨不做。
 * 分仓、金额、日期的具体校验在服务层做，提示文案由服务层给出。
 */
@Data
public class CashFlowCreateRequest {
    /** 必填：MANUAL 或 DISCIPLINE。 */
    @Size(max = 16)
    private String silo;

    /** 必填，必须大于 0，最多 6 位小数。 */
    private BigDecimal amount;

    /** 可选，缺省用组合的基准币种。 */
    @Size(max = 8)
    private String currency;

    /** 必填，格式 yyyy-MM-dd，不能晚于当前市场日期。 */
    @Size(max = 10)
    private String businessDate;

    @Size(max = 500)
    private String note;
}
