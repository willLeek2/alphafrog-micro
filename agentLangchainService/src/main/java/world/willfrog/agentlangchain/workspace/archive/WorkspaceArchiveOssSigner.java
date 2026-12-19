package world.willfrog.agentlangchain.workspace.archive;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.HttpMethod;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.common.comm.Protocol;
import com.aliyun.oss.model.GeneratePresignedUrlRequest;

import java.net.URL;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;

/**
 * 用阿里云对象存储官方开发包签发单对象短期链接。
 *
 * <p>PUT 必须带 {@code Content-Type: application/gzip}，与沙箱打包上传时发送的请求头一致。
 * GET、DELETE 不带正文类型。传入的 endpoint 若带 {@code http://} 或 {@code https://}，
 * 按原协议签发，不改写成另一种协议。</p>
 */
final class WorkspaceArchiveOssSigner {

    static final String PUT_CONTENT_TYPE = "application/gzip";
    static final long MIN_SIGNED_URL_TTL_SECONDS = 60L;
    static final long MAX_SIGNED_URL_TTL_SECONDS = 3600L;
    static final long DEFAULT_SIGNED_URL_TTL_SECONDS = 900L;

    static long clampTtlSeconds(long ttlSeconds) {
        return Math.min(Math.max(ttlSeconds, MIN_SIGNED_URL_TTL_SECONDS), MAX_SIGNED_URL_TTL_SECONDS);
    }

    enum Permission {
        GET,
        PUT,
        DELETE
    }

    private WorkspaceArchiveOssSigner() {
    }

    static String sign(
            Permission permission,
            String endpoint,
            String bucket,
            String objectKey,
            String accessKeyId,
            String accessKeySecret,
            Instant expiresAt) {
        Objects.requireNonNull(permission, "permission");
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(bucket, "bucket");
        Objects.requireNonNull(objectKey, "objectKey");
        Objects.requireNonNull(accessKeyId, "accessKeyId");
        Objects.requireNonNull(accessKeySecret, "accessKeySecret");
        Objects.requireNonNull(expiresAt, "expiresAt");
        WorkspaceArchiveOssKeys.requireAllowed(objectKey);
        OSS client = buildClient(endpoint, accessKeyId, accessKeySecret);
        try {
            GeneratePresignedUrlRequest request = new GeneratePresignedUrlRequest(
                    bucket, objectKey, toHttpMethod(permission));
            request.setExpiration(Date.from(expiresAt));
            if (permission == Permission.PUT) {
                request.setContentType(PUT_CONTENT_TYPE);
            }
            URL signed = client.generatePresignedUrl(request);
            return signed.toString();
        } finally {
            client.shutdown();
        }
    }

    private static OSS buildClient(String endpoint, String accessKeyId, String accessKeySecret) {
        ClientBuilderConfiguration configuration = new ClientBuilderConfiguration();
        String trimmed = endpoint.trim();
        if (trimmed.startsWith("http://")) {
            configuration.setProtocol(Protocol.HTTP);
        } else if (trimmed.startsWith("https://")) {
            configuration.setProtocol(Protocol.HTTPS);
        }
        return new OSSClientBuilder().build(trimmed, accessKeyId, accessKeySecret, configuration);
    }

    private static HttpMethod toHttpMethod(Permission permission) {
        return switch (permission) {
            case GET -> HttpMethod.GET;
            case PUT -> HttpMethod.PUT;
            case DELETE -> HttpMethod.DELETE;
        };
    }
}
