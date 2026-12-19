package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 控制面使用的 Redis 状态读写：任务取消标志、任务租约、有效租约计数。
 *
 * <p>键约定（impl-contract.md 第 4.1 节）：
 * <ul>
 *   <li>取消标志：{@code fetch:task:cancel:<taskUuid>}，值 {@code GRACEFUL} 或 {@code FORCE}，
 *       过期时间固定 24 小时（86400 秒）。只有控制面写，执行侧只读。</li>
 *   <li>租约：{@code fetch:task:lease:<taskUuid>}，值 JSON
 *       {@code {"instanceId":"...","expiresAt":<毫秒时间戳>,"attemptUuid":"...","attemptNo":<n>}}，
 *       写入时用 SET ... PX 设置过期时间（{@code lease_ttl_seconds * 1000} 毫秒）。</li>
 * </ul>
 * </p>
 *
 * <p>Redis 不可用时：取消标志写入失败只记日志（不中断数据库事务）；租约读取返回
 * {@code available=false}，让租约扫描跳过该任务而不是误判为「租约已过期」而重新派发。</p>
 */
@Service
@Slf4j
public class FetchRedisStateService {

    public static final String CANCEL_KEY_PREFIX = "fetch:task:cancel:";
    public static final String LEASE_KEY_PREFIX = "fetch:task:lease:";

    /** 取消标志的过期时间：24 小时。 */
    public static final long CANCEL_FLAG_TTL_SECONDS = 86400L;

    public static final String MODE_GRACEFUL = "GRACEFUL";
    public static final String MODE_FORCE = "FORCE";

    private static final long LEASE_SCAN_MAX_KEYS = 20000L;

    private final StringRedisTemplate stringRedisTemplate;

    /** 本进程的实例编号：{已有实例编号}#{进程启动随机 8 位十六进制}，进程内不变。 */
    private final String instanceId;

    /** 比较租约值后再删除，避免误删新尝试刚写入的租约。 */
    private static final DefaultRedisScript<Long> DELETE_IF_EQUALS_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    public FetchRedisStateService(
            StringRedisTemplate stringRedisTemplate,
            @Value("${spring.application.instance-id:${HOSTNAME:unknown}}") String baseInstanceId) {
        this.stringRedisTemplate = stringRedisTemplate;
        String base = (baseInstanceId == null || baseInstanceId.isBlank()) ? "unknown" : baseInstanceId.trim();
        this.instanceId = base + "#" + randomHex8();
    }

    private static String randomHex8() {
        byte[] bytes = new byte[4];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(8);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public String getInstanceId() {
        return instanceId;
    }

    public static String cancelKey(String taskUuid) {
        return CANCEL_KEY_PREFIX + taskUuid;
    }

    public static String leaseKey(String taskUuid) {
        return LEASE_KEY_PREFIX + taskUuid;
    }

    // ==================== 取消标志 ====================

    /**
     * 写取消标志（GRACEFUL 或 FORCE），TTL 24 小时。
     *
     * @return Redis 写入成功返回 true；Redis 异常时记日志并返回 false（不影响数据库事务）
     */
    public boolean setCancelFlag(String taskUuid, String mode) {
        if (taskUuid == null || taskUuid.isBlank() || mode == null) {
            return false;
        }
        try {
            stringRedisTemplate.opsForValue().set(
                    cancelKey(taskUuid), mode, Duration.ofSeconds(CANCEL_FLAG_TTL_SECONDS));
            return true;
        } catch (Exception e) {
            log.error("写入 Redis 取消标志失败 taskUuid={} mode={}", taskUuid, mode, e);
            return false;
        }
    }

    /** 读取消标志；不存在返回 null；Redis 异常记日志并返回 null（调用方按「拿不到标志」处理）。 */
    public String getCancelFlag(String taskUuid) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return null;
        }
        try {
            return stringRedisTemplate.opsForValue().get(cancelKey(taskUuid));
        } catch (Exception e) {
            log.warn("读取 Redis 取消标志失败 taskUuid={}", taskUuid, e);
            return null;
        }
    }

    public boolean deleteCancelFlag(String taskUuid) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(stringRedisTemplate.delete(cancelKey(taskUuid)));
        } catch (Exception e) {
            log.warn("删除 Redis 取消标志失败 taskUuid={}", taskUuid, e);
            return false;
        }
    }

    // ==================== 租约 ====================

    /** 租约内容（值 JSON 结构）。expiresAt 是 epoch 毫秒时间戳。 */
    public record LeaseInfo(String instanceId, long expiresAt, String attemptUuid, Integer attemptNo) {
        public String toJson() {
            JSONObject obj = new JSONObject();
            obj.put("instanceId", instanceId);
            obj.put("expiresAt", expiresAt);
            obj.put("attemptUuid", attemptUuid);
            obj.put("attemptNo", attemptNo);
            return obj.toJSONString();
        }

        public static LeaseInfo parseOrNull(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            try {
                JSONObject obj = JSON.parseObject(raw);
                if (obj == null) {
                    return null;
                }
                Long expiresAt = obj.getLong("expiresAt");
                if (expiresAt == null) {
                    return null;
                }
                return new LeaseInfo(
                        obj.getString("instanceId"),
                        expiresAt,
                        obj.getString("attemptUuid"),
                        obj.getInteger("attemptNo"));
            } catch (Exception e) {
                return null;
            }
        }
    }

    /** 读租约的结果：available=false 表示 Redis 不可用（调用方必须跳过，不要当成租约不存在）。 */
    public record LeaseReadResult(boolean available, LeaseInfo lease) {
        public static LeaseReadResult unavailable() {
            return new LeaseReadResult(false, null);
        }

        public static LeaseReadResult of(LeaseInfo lease) {
            return new LeaseReadResult(true, lease);
        }
    }

    /** 写租约（SET key value PX ttlMillis）。返回是否成功。 */
    public boolean writeLease(String taskUuid, LeaseInfo lease, int ttlSeconds) {
        if (taskUuid == null || taskUuid.isBlank() || lease == null) {
            return false;
        }
        int safeTtl = Math.max(1, ttlSeconds);
        try {
            stringRedisTemplate.opsForValue().set(
                    leaseKey(taskUuid), lease.toJson(), Duration.ofMillis(safeTtl * 1000L));
            return true;
        } catch (Exception e) {
            log.error("写入 Redis 租约失败 taskUuid={} attemptUuid={}", taskUuid, lease.attemptUuid(), e);
            return false;
        }
    }

    /** 读租约。Redis 异常返回 available=false。值不存在或非法时 lease=null（available=true）。 */
    public LeaseReadResult readLease(String taskUuid) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return LeaseReadResult.of(null);
        }
        try {
            String raw = stringRedisTemplate.opsForValue().get(leaseKey(taskUuid));
            return LeaseReadResult.of(LeaseInfo.parseOrNull(raw));
        } catch (Exception e) {
            log.warn("读取 Redis 租约失败 taskUuid={}", taskUuid, e);
            return LeaseReadResult.unavailable();
        }
    }

    /** 无条件删除租约（强制取消、删除批次时使用）。 */
    public boolean deleteLease(String taskUuid) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(stringRedisTemplate.delete(leaseKey(taskUuid)));
        } catch (Exception e) {
            log.warn("删除 Redis 租约失败 taskUuid={}", taskUuid, e);
            return false;
        }
    }

    /**
     * 仅当租约当前值属于指定尝试时才删除（比较并删除，避免删掉新尝试写入的租约）。
     * 租约不存在或已被别的尝试覆盖时不删除。
     */
    public boolean deleteLeaseIfAttemptMatches(String taskUuid, String expectedAttemptUuid) {
        if (taskUuid == null || taskUuid.isBlank() || expectedAttemptUuid == null) {
            return false;
        }
        try {
            LeaseReadResult read = readLease(taskUuid);
            if (!read.available() || read.lease() == null) {
                return false;
            }
            if (!expectedAttemptUuid.equals(read.lease().attemptUuid())) {
                return false;
            }
            String raw = stringRedisTemplate.opsForValue().get(leaseKey(taskUuid));
            if (raw == null) {
                return false;
            }
            Long deleted = stringRedisTemplate.execute(
                    DELETE_IF_EQUALS_SCRIPT, List.of(leaseKey(taskUuid)), raw);
            return deleted != null && deleted > 0;
        } catch (Exception e) {
            log.warn("条件删除 Redis 租约失败 taskUuid={} attemptUuid={}", taskUuid, expectedAttemptUuid, e);
            return false;
        }
    }

    /**
     * 统计当前仍然有效的租约键数量（列表接口的 runningLeases）。
     *
     * <p>用 SCAN 游标遍历 {@code fetch:task:lease:*}，不阻塞 Redis；对每个键读值并检查
     * {@code expiresAt > now}（值无法解析但键存在时按有效计，因为键本身就带 TTL）。
     * Redis 不可用时返回 0 并记日志。</p>
     */
    public int countActiveLeases() {
        long now = System.currentTimeMillis();
        try {
            List<String> keys = new ArrayList<>();
            ScanOptions options = ScanOptions.scanOptions()
                    .match(LEASE_KEY_PREFIX + "*")
                    .count(200)
                    .build();
            try (Cursor<String> cursor = stringRedisTemplate.scan(options)) {
                while (cursor.hasNext() && keys.size() < LEASE_SCAN_MAX_KEYS) {
                    keys.add(cursor.next());
                }
            }
            if (keys.isEmpty()) {
                return 0;
            }
            int active = 0;
            AtomicInteger cursorIdx = new AtomicInteger(0);
            while (cursorIdx.get() < keys.size()) {
                int from = cursorIdx.get();
                int to = Math.min(from + 100, keys.size());
                List<String> batch = keys.subList(from, to);
                List<String> values = stringRedisTemplate.opsForValue().multiGet(batch);
                cursorIdx.set(to);
                if (values == null) {
                    continue;
                }
                for (int i = 0; i < batch.size() && i < values.size(); i++) {
                    String raw = values.get(i);
                    if (raw == null) {
                        continue;
                    }
                    LeaseInfo lease = LeaseInfo.parseOrNull(raw);
                    if (lease == null || lease.expiresAt() > now) {
                        active++;
                    }
                }
            }
            return active;
        } catch (Exception e) {
            log.warn("统计 Redis 有效租约数量失败，返回 0", e);
            return 0;
        }
    }

    /** 原始值读取（调试/测试用）。 */
    public String rawCancelValue(String taskUuid) {
        try {
            return stringRedisTemplate.opsForValue().get(cancelKey(taskUuid));
        } catch (Exception e) {
            return null;
        }
    }

    static String toUtf8(String value) {
        return value == null ? null : new String(value.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }
}
