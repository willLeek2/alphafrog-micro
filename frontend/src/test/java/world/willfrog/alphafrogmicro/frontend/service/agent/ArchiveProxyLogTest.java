package world.willfrog.alphafrogmicro.frontend.service.agent;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ArchiveProxyLogTest {

    @Test
    void withoutQueryStripsSignedQueryString() {
        assertEquals(
                "https://oss.example/obj",
                ArchiveProxyLog.withoutQuery("https://oss.example/obj?Expires=1&Signature=secret"));
        assertEquals(
                "Server returned HTTP response code: 403 for URL: https://oss.example/obj",
                ArchiveProxyLog.withoutQuery(
                        "Server returned HTTP response code: 403 for URL: https://oss.example/obj?Expires=1&Signature=secret"));
        assertEquals("no-query", ArchiveProxyLog.withoutQuery("no-query"));
        assertNull(ArchiveProxyLog.withoutQuery(null));
    }

    @Test
    void redactedIoExceptionDropsCauseAndQuery() {
        IOException original = new IOException(
                "Failed https://oss.example/obj?Expires=1&Signature=secret");
        IOException redacted = ArchiveProxyLog.redactedIoException(original);
        assertEquals("Failed https://oss.example/obj", redacted.getMessage());
        assertNull(redacted.getCause());
    }

    @Test
    void forAdminErrorBodyRemovesSignedUrlFromClientJson() {
        assertEquals(
                "读取归档内容失败",
                ArchiveProxyLog.forAdminErrorBody(
                        "Failed https://oss.example/obj?Expires=1&Signature=secret"));
        assertEquals("对象存储签发服务暂不可用", ArchiveProxyLog.forAdminErrorBody("对象存储签发服务暂不可用"));
        assertEquals("归档对象大小与版本记录不一致", ArchiveProxyLog.forAdminErrorBody("归档对象大小与版本记录不一致"));
    }
}
