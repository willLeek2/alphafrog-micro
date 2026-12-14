package world.willfrog.alphafrogmicro.portfolioservice;

/**
 * 组合服务把业务错误放进 Dubbo 异常消息时使用的前缀。
 * portfolioService 的 PortfolioDubboServiceImpl.call 写入这个前缀，
 * frontend 的 PortfolioController.handleRpcError 按这个前缀解析错误码。
 */
public final class PortfolioRpcMarkers {
    public static final String BIZ_PREFIX = "PF";

    private PortfolioRpcMarkers() {
    }
}
