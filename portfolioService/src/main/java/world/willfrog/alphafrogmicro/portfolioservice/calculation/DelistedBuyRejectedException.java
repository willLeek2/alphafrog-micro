package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 已退市标的不允许买入。
 */
public class DelistedBuyRejectedException extends RuntimeException {
    public static final String DEFAULT_REASON = "标的已退市，不可买入";

    public DelistedBuyRejectedException() {
        super(DEFAULT_REASON);
    }

    public DelistedBuyRejectedException(String reason) {
        super(reason);
    }
}
