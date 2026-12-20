package world.willfrog.alphafrogmicro.frontend.service.agent;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 用编排服务当场签发的只读短期链接，从对象存储读取归档对象。认证网关不持有长期密钥。
 */
public interface WorkspaceArchiveObjectFetcher {

    OpenedArchiveObject open(String signedGetUrl) throws IOException;

    final class OpenedArchiveObject implements Closeable {
        private final InputStream body;
        private final long contentLength;
        private final Closeable closer;
        private final AtomicBoolean closed = new AtomicBoolean();

        public OpenedArchiveObject(InputStream body, long contentLength, Closeable closer) {
            this.body = body;
            this.contentLength = contentLength;
            this.closer = closer;
        }

        public InputStream body() {
            return body;
        }

        public long contentLength() {
            return contentLength;
        }

        @Override
        public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            IOException first = null;
            try {
                body.close();
            } catch (IOException ex) {
                first = ex;
            }
            try {
                closer.close();
            } catch (IOException ex) {
                if (first == null) {
                    first = ex;
                } else {
                    first.addSuppressed(ex);
                }
            }
            if (first != null) {
                throw first;
            }
        }
    }
}
