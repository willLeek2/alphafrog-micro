package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 行情服务或指标计算服务不可用时抛出，由组合指标入口映射为业务错误码 503。
 */
public class MetricServiceUnavailableException extends RuntimeException {

    public MetricServiceUnavailableException(String message) {
        super(message);
    }

    public MetricServiceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
