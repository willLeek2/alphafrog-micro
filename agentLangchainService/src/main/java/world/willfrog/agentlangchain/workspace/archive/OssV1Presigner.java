package world.willfrog.agentlangchain.workspace.archive;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 用 JDK 哈希运算签发阿里云对象存储兼容的单对象短期链接。不引入官方开发包。
 */
public final class OssV1Presigner {

    public enum Permission {
        GET,
        PUT,
        DELETE
    }

    private OssV1Presigner() {
    }

    public static String sign(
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
        long expires = expiresAt.getEpochSecond();
        String resource = "/" + bucket + "/" + objectKey;
        String stringToSign = permission.name() + "\n\n\n" + expires + "\n" + resource;
        String signature = hmacSha1(accessKeySecret, stringToSign);
        String encodedKey = encodePath(objectKey);
        String encodedSignature = urlEncode(signature);
        String encodedAccessKey = urlEncode(accessKeyId);
        String host = bucket + "." + stripScheme(endpoint);
        return "https://" + host + "/" + encodedKey
                + "?OSSAccessKeyId=" + encodedAccessKey
                + "&Expires=" + expires
                + "&Signature=" + encodedSignature;
    }

    static String hmacSha1(String secret, String stringToSign) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            byte[] raw = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(raw);
        } catch (Exception exception) {
            throw new IllegalStateException("无法计算对象存储签名", exception);
        }
    }

    private static String stripScheme(String endpoint) {
        String trimmed = endpoint.trim();
        if (trimmed.startsWith("https://")) {
            return trimmed.substring("https://".length());
        }
        if (trimmed.startsWith("http://")) {
            return trimmed.substring("http://".length());
        }
        return trimmed;
    }

    private static String encodePath(String objectKey) {
        String[] parts = objectKey.split("/", -1);
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < parts.length; index++) {
            if (index > 0) {
                builder.append('/');
            }
            builder.append(urlEncode(parts[index]));
        }
        return builder.toString();
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    public static String permissionVerb(Permission permission) {
        return permission.name().toLowerCase(Locale.ROOT);
    }
}
