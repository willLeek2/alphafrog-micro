package world.willfrog.alphafrogmicro.frontend.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 抓取控制面事务级咨询锁的命名空间与键计算。
 *
 * <p>PostgreSQL 的 {@code pg_advisory_xact_lock(int, int)} 有两个 32 位整数参数：
 * 第一个是命名空间，用来把不同业务的锁彻底隔开；第二个是业务键的 32 位哈希。
 * 两个命名空间不同，所以即使哈希偶然相同也不会互相阻塞。哈希碰撞最多让两个不相关请求
 * 多串行一次，不会造成正确性问题。</p>
 */
public final class FetchAdvisoryLockKeys {

    /** 批次创建幂等键锁的命名空间：同一 (operator, action, idempotencyKey) 互斥。 */
    public static final int IDEMPOTENCY_NAMESPACE = 0x41464801;

    /** 按管理员用户并发配额锁的命名空间：同一 createdBy 的用户创建检查与插入互斥。 */
    public static final int QUOTA_NAMESPACE = 0x41464802;

    private FetchAdvisoryLockKeys() {
    }

    /**
     * 幂等键锁的键：由 (operatorId, action, idempotencyKey) 计算，确保同键只有一把锁。
     */
    public static int idempotencyKey(String operatorId, String action, String idempotencyKey) {
        return hash32("fetch-idem\u0000" + operatorId + "\u0000" + action + "\u0000" + idempotencyKey);
    }

    /**
     * 管理员配额锁的键：由创建人登录名 createdBy 计算。
     */
    public static int quotaKey(String createdBy) {
        return hash32("fetch-quota\u0000" + createdBy);
    }

    static int hash32(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return ((bytes[0] & 0xFF) << 24)
                    | ((bytes[1] & 0xFF) << 16)
                    | ((bytes[2] & 0xFF) << 8)
                    | (bytes[3] & 0xFF);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
