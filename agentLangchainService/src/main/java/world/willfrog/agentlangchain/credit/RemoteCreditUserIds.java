package world.willfrog.agentlangchain.credit;

import java.util.Optional;

/** 把请求里的用户编号解析成长整型。空字符串由调用方先按参数错误处理。 */
final class RemoteCreditUserIds {

    private RemoteCreditUserIds() {
    }

    static Optional<Long> parse(String text) {
        if (text == null || text.isEmpty()) {
            return Optional.empty();
        }
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (ch < '0' || ch > '9') {
                return Optional.empty();
            }
        }
        try {
            return Optional.of(Long.parseLong(text));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }
}
