package world.willfrog.alphafrogmicro.frontend.service.agent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;

/**
 * 用 JDK 连接读取对象存储只读短期链接。读超时只约束管理员下载代理，默认 30 分钟。
 */
@Component
public class HttpUrlArchiveObjectFetcher implements WorkspaceArchiveObjectFetcher {

    private final int connectTimeoutMillis;
    private final int readTimeoutMillis;

    public HttpUrlArchiveObjectFetcher(
            @Value("${alphafrog.workspace-archive.admin-proxy-connect-timeout-millis:10000}")
            int connectTimeoutMillis,
            @Value("${alphafrog.workspace-archive.admin-proxy-read-timeout-millis:1800000}")
            int readTimeoutMillis) {
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.readTimeoutMillis = readTimeoutMillis;
    }

    @Override
    public OpenedArchiveObject open(String signedGetUrl) throws IOException {
        if (signedGetUrl == null || signedGetUrl.isBlank()) {
            throw new IOException("missing signed get url");
        }
        URL url = URI.create(signedGetUrl).toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(connectTimeoutMillis);
        connection.setReadTimeout(readTimeoutMillis);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        int status;
        try {
            status = connection.getResponseCode();
        } catch (IOException ex) {
            connection.disconnect();
            throw ArchiveProxyLog.redactedIoException(ex);
        }
        if (status != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new IOException("object store HTTP " + status);
        }
        long contentLength = connection.getContentLengthLong();
        InputStream body;
        try {
            body = connection.getInputStream();
        } catch (IOException ex) {
            connection.disconnect();
            throw ArchiveProxyLog.redactedIoException(ex);
        }
        return new OpenedArchiveObject(body, contentLength, connection::disconnect);
    }
}
