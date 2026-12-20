package world.willfrog.alphafrogmicro.frontend.service.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 已通过鉴权、大小核对和审计写入的归档对象流。写出时并行计算 SHA-256，只用于核对日志。
 */
public final class AdminArchiveStream implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(AdminArchiveStream.class);
    private static final int BUFFER_SIZE = 64 * 1024;
    static final long DEFAULT_TRANSFER_TIMEOUT_MILLIS = 1_800_000L;

    private final WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened;
    private final long expectedBytes;
    private final String expectedSha256;
    private final String runId;
    private final String versionId;
    private final long transferTimeoutMillis;
    private final AtomicBoolean closed = new AtomicBoolean();

    public AdminArchiveStream(WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened,
                              long expectedBytes,
                              String expectedSha256,
                              String runId,
                              String versionId) {
        this(opened, expectedBytes, expectedSha256, runId, versionId, DEFAULT_TRANSFER_TIMEOUT_MILLIS);
    }

    public AdminArchiveStream(WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened,
                              long expectedBytes,
                              String expectedSha256,
                              String runId,
                              String versionId,
                              long transferTimeoutMillis) {
        this.opened = opened;
        this.expectedBytes = expectedBytes;
        this.expectedSha256 = expectedSha256;
        this.runId = runId;
        this.versionId = versionId;
        this.transferTimeoutMillis = transferTimeoutMillis <= 0L
                ? DEFAULT_TRANSFER_TIMEOUT_MILLIS
                : transferTimeoutMillis;
    }

    public long contentLength() {
        return expectedBytes;
    }

    public void writeTo(OutputStream output) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            closeQuietly();
            throw new IOException("SHA-256 unavailable", ex);
        }
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(transferTimeoutMillis);
        long copied = 0L;
        byte[] buffer = new byte[BUFFER_SIZE];
        boolean hasHeldByte = false;
        byte heldByte = 0;
        try {
            InputStream input = opened.body();
            while (true) {
                if (System.nanoTime() > deadlineNanos) {
                    throw new IOException("archive proxy transfer timed out");
                }
                int read;
                try {
                    read = input.read(buffer);
                } catch (IOException ex) {
                    throw ArchiveProxyLog.redactedIoException(ex);
                }
                if (read < 0) {
                    break;
                }
                if (read == 0) {
                    continue;
                }
                digest.update(buffer, 0, read);
                copied += read;
                if (hasHeldByte) {
                    output.write(heldByte);
                }
                if (read == 1) {
                    heldByte = buffer[0];
                } else {
                    output.write(buffer, 0, read - 1);
                    heldByte = buffer[read - 1];
                }
                hasHeldByte = true;
            }
            String actual = HexFormat.of().formatHex(digest.digest());
            boolean digestMatches = expectedSha256 != null && expectedSha256.equalsIgnoreCase(actual);
            boolean sizeMatches = copied == expectedBytes;
            if (!digestMatches || !sizeMatches) {
                log.error(
                        "WORKSPACE_ARCHIVE_ADMIN_PROXY_DIGEST_MISMATCH runId={} versionId={} expectedBytes={} copied={} expectedSha256={} actualSha256={}",
                        runId, versionId, expectedBytes, copied, expectedSha256, actual);
                throw new IOException("archive stream digest or size mismatch");
            }
            if (hasHeldByte) {
                output.write(heldByte);
            }
            output.flush();
        } finally {
            close();
        }
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        opened.close();
    }

    private void closeQuietly() {
        try {
            close();
        } catch (IOException ignored) {
            // 进入写出前的摘要算法失败只关闭上游连接。
        }
    }
}
