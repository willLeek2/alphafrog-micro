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
}
