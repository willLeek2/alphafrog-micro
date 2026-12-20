package world.willfrog.alphafrogmicro.frontend.service.agent;

import java.io.IOException;

/**
 * 去掉对象存储短期链接查询参数，避免签名串进入日志和异常消息。
 */
final class ArchiveProxyLog {

    private ArchiveProxyLog() {
    }

    static String withoutQuery(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        int query = text.indexOf('?');
        if (query < 0) {
            return text;
        }
        return text.substring(0, query);
    }

    static IOException redactedIoException(Exception ex) {
        String message = withoutQuery(ex == null ? null : ex.getMessage());
        if (message == null || message.isBlank()) {
            return new IOException("archive proxy read failed");
        }
        return new IOException(message);
    }
}
