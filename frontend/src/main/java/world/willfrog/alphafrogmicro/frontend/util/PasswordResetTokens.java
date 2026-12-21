package world.willfrog.alphafrogmicro.frontend.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 找回密码令牌与日志脱敏工具。
 * <p>
 * 明文令牌只存在于内存与邮件链接中，Redis 仅保存 SHA-256 小写十六进制摘要。
 */
public final class PasswordResetTokens {

    private static final int TOKEN_BYTE_LENGTH = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private PasswordResetTokens() {
    }

    /**
     * 生成 32 字节随机令牌，使用 URL-safe Base64 无填充编码，长度为 43 个字符。
     */
    public static String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTE_LENGTH];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 计算令牌的 SHA-256 摘要，返回 64 位小写十六进制字符串。
     */
    public static String sha256Hex(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((token == null ? "" : token).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * 邮箱脱敏：本地部分保留首字符，例如 alice@example.com -> a***@example.com。
     */
    public static String maskEmail(String email) {
        if (email == null) {
            return "***";
        }
        String trimmed = email.trim();
        int at = trimmed.indexOf('@');
        if (at <= 0 || at == trimmed.length() - 1) {
            return "***";
        }
        return trimmed.charAt(0) + "***@" + trimmed.substring(at + 1);
    }

    /**
     * 用户名脱敏：长度不小于 3 时保留首尾字符，例如 alice -> a***e；否则记为 ***。
     */
    public static String maskUsername(String username) {
        if (username == null || username.length() < 3) {
            return "***";
        }
        return username.charAt(0) + "***" + username.charAt(username.length() - 1);
    }
}
