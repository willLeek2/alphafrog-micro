package world.willfrog.alphafrogmicro.frontend.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 网关读取冻结结果时，先对 contentCanonical 的 UTF-8 字节做 SHA-256，
 * 与 contentSha256 一致后再解析 JSON。解析后再序列化会改变空白和键顺序，不能用来核对。
 */
public final class ResultSnapshotIntegrity {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ResultSnapshotIntegrity() {
    }

    public static boolean matches(String contentCanonical, String expectedSha256) {
        if (contentCanonical == null || expectedSha256 == null || expectedSha256.isBlank()) {
            return false;
        }
        return sha256Hex(contentCanonical).equals(expectedSha256);
    }

    public static JsonNode parseAfterHashCheck(String contentCanonical, String expectedSha256) {
        if (!matches(contentCanonical, expectedSha256)) {
            throw new IllegalStateException("CONTENT_HASH_MISMATCH");
        }
        try {
            return MAPPER.readTree(contentCanonical);
        } catch (Exception ex) {
            throw new IllegalStateException("CONTENT_HASH_MISMATCH", ex);
        }
    }

    public static String sha256Hex(String contentCanonical) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256")
                    .digest(contentCanonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            hex.append(Character.forDigit((b >> 4) & 0xf, 16));
            hex.append(Character.forDigit(b & 0xf, 16));
        }
        return hex.toString();
    }
}
