package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 严格回测引擎尚未接入真实成交逻辑。
 */
public class EngineNotReadyException extends RuntimeException {
    public static final String DEFAULT_REASON = "严格回测引擎未就绪";

    public EngineNotReadyException() {
        super(DEFAULT_REASON);
    }

    public EngineNotReadyException(String reason) {
        super(reason);
    }
}
