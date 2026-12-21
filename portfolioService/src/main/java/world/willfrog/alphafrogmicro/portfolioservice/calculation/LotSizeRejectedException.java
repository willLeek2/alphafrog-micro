package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 下单数量不满足手数规则时拒绝。
 */
public class LotSizeRejectedException extends RuntimeException {
    public LotSizeRejectedException(String reason) {
        super(reason);
    }
}
