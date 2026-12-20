package world.willfrog.alphafrogmicro.frontend.service.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 已通过鉴权、大小核对和审计写入的归档对象流。写出时并行计算 SHA-256，只用于核对日志。
 */
public final class AdminArchiveStream {

    private static final Logger log = LoggerFactory.getLogger(AdminArchiveStream.class);
    private static final int BUFFER_SIZE = 8192;

    private final WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened;
    private final long expectedBytes;
    private final String expectedSha256;
    private final String runId;
    private final String versionId;

    public AdminArchiveStream(WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened,
                              long expectedBytes,
                              String expectedSha256,
                              String runId,
                              String versionId) {
        this.opened = opened;
        this.expectedBytes = expectedBytes;
        this.expectedSha256 = expectedSha256;
        this.runId = runId;
        this.versionId = versionId;
    }

    public long contentLength() {
        return expectedBytes;
    }

    public StreamingResponseBody toStreamingBody() {
        return this::copyAndVerify;
    }

    private void copyAndVerify(OutputStream output) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            opened.close();
            throw new IOException("SHA-256 unavailable", ex);
        }
        long copied = 0L;
        byte[] buffer = new byte[BUFFER_SIZE];
        try {
            InputStream input = opened.body();
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
                copied += read;
            }
            output.flush();
        } finally {
            opened.close();
        }
        String actual = HexFormat.of().formatHex(digest.digest());
        boolean digestMatches = expectedSha256 != null && expectedSha256.equalsIgnoreCase(actual);
        boolean sizeMatches = copied == expectedBytes;
        if (digestMatches && sizeMatches) {
            return;
        }
        log.error(
                "WORKSPACE_ARCHIVE_ADMIN_PROXY_DIGEST_MISMATCH runId={} versionId={} expectedBytes={} copied={} expectedSha256={} actualSha256={}",
                runId, versionId, expectedBytes, copied, expectedSha256, actual);
        throw new IOException("archive stream digest or size mismatch");
    }
}
