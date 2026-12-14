package world.willfrog.alphafrogmicro.portfolioservice;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 组合服务把业务错误放进 Dubbo 异常消息时使用的前缀。
 * portfolioService 的 PortfolioDubboServiceImpl.call 写入这个前缀，
 * frontend 的 PortfolioController.handleRpcError 按这个前缀解析错误码。
 */
public final class PortfolioRpcMarkers {
    public static final String BIZ_PREFIX = "PF";

    // Triple 把业务异常编成 UNKNOWN，客户端 isBiz() 为 false。
    // 实际报文可能包在 ExecutionException 里，例如
    // "java.util.concurrent.ExecutionException: org.apache.dubbo.rpc.StatusRpcException: UNKNOWN : PF400 组合名称不能为空"。
    // 因此用 find() 在整段消息里定位，而不是要求整串从 PF 开头。
    private static final Pattern BIZ_PAYLOAD = Pattern.compile(
            "(?:^|[A-Z_]+\\s*:\\s*)" + Pattern.quote(BIZ_PREFIX) + "(\\d+)\\s+(.*)$",
            Pattern.DOTALL);

    private PortfolioRpcMarkers() {
    }

    /**
     * @return [错误码, 提示文案]，找不到业务前缀时返回 null
     */
    public static String[] parseBizPayload(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        Matcher matcher = BIZ_PAYLOAD.matcher(message);
        if (!matcher.find()) {
            return null;
        }
        return new String[] { matcher.group(1), matcher.group(2).trim() };
    }
}
