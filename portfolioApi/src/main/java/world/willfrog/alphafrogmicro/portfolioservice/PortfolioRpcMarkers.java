package world.willfrog.alphafrogmicro.portfolioservice;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 组合服务把业务错误放进 Dubbo 异常消息时使用的前缀。
 * portfolioService 的 PortfolioDubboServiceImpl.call 写入这个前缀，
 * frontend 的 PortfolioController.handleRpcError 按同一规则解析错误码和提示。
 */
public final class PortfolioRpcMarkers {
    public static final String BIZ_PREFIX = "PF";

    // Triple 把业务异常编成 UNKNOWN，客户端 isBiz() 为 false。
    // 实际报文可能包在 ExecutionException 里，例如
    // "java.util.concurrent.ExecutionException: org.apache.dubbo.rpc.StatusRpcException: UNKNOWN : PF400 ..."。
    // 因此用 find() 在整段消息里定位，而不是要求整串从 PF 开头。
    private static final Pattern BIZ_PAYLOAD = Pattern.compile(
            "(?:^|[A-Z_]+\\s*:\\s*)" + Pattern.quote(BIZ_PREFIX) + "(\\d+)(?:\\|([A-Z0-9_]+))?\\s+(.*)$",
            Pattern.DOTALL);

    private PortfolioRpcMarkers() {
    }

    public static String formatBizPayload(int code, String userMessage) {
        return formatBizPayload(code, null, userMessage);
    }

    public static String formatBizPayload(int code, String errorCode, String userMessage) {
        String head = BIZ_PREFIX + code;
        if (errorCode != null && !errorCode.isBlank()) {
            head = head + "|" + errorCode;
        }
        return head + " " + encodeUserMessage(userMessage == null ? "" : userMessage);
    }

    /**
     * @return [数字错误码, 提示文案, 业务错误码]，找不到业务前缀时返回 null；没有业务错误码时第三项为空字符串
     */
    public static String[] parseBizPayload(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        Matcher matcher = BIZ_PAYLOAD.matcher(message);
        if (!matcher.find()) {
            return null;
        }
        String errorCode = matcher.group(2) == null ? "" : matcher.group(2);
        return new String[] { matcher.group(1), decodeUserMessage(matcher.group(3).trim()), errorCode };
    }

    /**
     * gRPC 的 grpc-message 只保证可打印 ASCII。当前仓库 Dubbo 3.3.2 的 Triple
     * 回退路径会把中文原样写入该头，经过 HPACK 后变成问号。这里先把提示编成百分号形式，
     * 只使用 ASCII，网关再还原。
     */
    static String encodeUserMessage(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length * 3);
        for (byte b : bytes) {
            int value = b & 0xff;
            if (value >= 0x20 && value <= 0x7e && value != '%' && value != '+') {
                out.append((char) value);
            } else {
                out.append('%');
                if (value < 0x10) {
                    out.append('0');
                }
                out.append(Integer.toHexString(value).toUpperCase());
            }
        }
        return out.toString();
    }

    static String decodeUserMessage(String text) {
        String current = text;
        for (int i = 0; i < 2; i++) {
            if (current.indexOf('%') < 0) {
                return current;
            }
            String decoded = percentDecodeOnce(current);
            if (decoded.equals(current)) {
                return current;
            }
            current = decoded;
        }
        return current;
    }

    private static String percentDecodeOnce(String text) {
        byte[] out = new byte[text.length() * 3];
        int n = 0;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '%' && i + 2 < text.length()) {
                int hi = hexValue(text.charAt(i + 1));
                int lo = hexValue(text.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    out[n++] = (byte) ((hi << 4) + lo);
                    i += 3;
                    continue;
                }
            }
            if (c > 255) {
                byte[] rest = text.substring(i).getBytes(StandardCharsets.UTF_8);
                byte[] mixed = new byte[n + rest.length];
                System.arraycopy(out, 0, mixed, 0, n);
                System.arraycopy(rest, 0, mixed, n, rest.length);
                return new String(mixed, StandardCharsets.UTF_8);
            }
            out[n++] = (byte) c;
            i++;
        }
        return new String(out, 0, n, StandardCharsets.UTF_8);
    }

    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        return -1;
    }
}
