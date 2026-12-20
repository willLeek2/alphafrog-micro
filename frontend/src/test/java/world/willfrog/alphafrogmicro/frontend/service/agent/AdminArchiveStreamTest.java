package world.willfrog.alphafrogmicro.frontend.service.agent;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminArchiveStreamTest {

    @Test
    void writeToTimesOutWhenWallClockDeadlinePasses() {
        AtomicBoolean closed = new AtomicBoolean();
        InputStream slow = new InputStream() {
            private int reads;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                try {
                    Thread.sleep(80L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
                if (reads++ > 0) {
                    return -1;
                }
                buffer[offset] = 'a';
                return 1;
            }
        };
        WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened =
                new WorkspaceArchiveObjectFetcher.OpenedArchiveObject(slow, 1L, () -> closed.set(true));
        AdminArchiveStream stream = new AdminArchiveStream(opened, 1L, "abc", "run-1", "v1", 30L);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        IOException thrown = assertThrows(IOException.class, () -> stream.writeTo(out));
        assertEquals("archive proxy transfer timed out", thrown.getMessage());
        assertTrue(closed.get());
        assertTrue(out.size() < 1);
    }

    @Test
    void writeToHoldsLastByteUntilDigestMatches() throws Exception {
        byte[] payload = "hello world!".getBytes(StandardCharsets.US_ASCII);
        AtomicBoolean closed = new AtomicBoolean();
        AdminArchiveStream stream = new AdminArchiveStream(
                new WorkspaceArchiveObjectFetcher.OpenedArchiveObject(
                        new java.io.ByteArrayInputStream(payload), payload.length, () -> closed.set(true)),
                payload.length,
                sha256(payload),
                "run-1",
                "v1",
                1_800_000L);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.writeTo(out);
        assertArrayEquals(payload, out.toByteArray());
        assertTrue(closed.get());
    }

    @Test
    void writeToRedactsQueryFromUpstreamException() {
        InputStream failing = new InputStream() {
            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                throw new IOException("Server returned HTTP response code: 403 for URL: https://oss.example/obj?Expires=1&Signature=secret");
            }
        };
        AdminArchiveStream stream = new AdminArchiveStream(
                new WorkspaceArchiveObjectFetcher.OpenedArchiveObject(failing, 12L, () -> { }),
                12L,
                "abc",
                "run-1",
                "v1",
                1_800_000L);

        IOException thrown = assertThrows(IOException.class, () -> stream.writeTo(new ByteArrayOutputStream()));
        assertEquals(
                "Server returned HTTP response code: 403 for URL: https://oss.example/obj",
                thrown.getMessage());
        assertTrue(thrown.getCause() == null);
    }

    private static String sha256(byte[] payload) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
    }
}
