package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.domestic.fetch.config.FetchJobsConfig;

import java.util.Collections;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * 执行侧 Redis 租约与取消标志读写。
 *
 * <p>键约定（契约 §4.1）：
 * <ul>
 *   <li>租约：{@code fetch:task:lease:<taskUuid>}，值 JSON
 *       {@code {"instanceId":"<instanceId>#<random8>","expiresAt":<epochMillis>,"attemptUuid":"...","attemptNo":<n>}}，
 *       写入用 {@code SET key value PX ttl*1000}；续期时用 Lua 比较 attemptUuid 是否仍是自己，防止旧尝试覆盖新尝试的租约。</li>
 *   <li>取消标志：{@code fetch:task:cancel:<taskUuid>}（值 GRACEFUL / FORCE，TTL 24 小时，由控制面写入，执行侧只读）。</li>
 * </ul></p>
 */
@Component
@Slf4j
public class FetchTaskLeaseManager {

    public static final String LEASE_KEY_PREFIX = "fetch:task:lease:";
    public static final String CANCEL_KEY_PREFIX = "fetch:task:cancel:";
    public static final String CANCEL_MODE_GRACEFUL = "GRACEFUL";
    public static final String CANCEL_MODE_FORCE = "FORCE";
    /** 续租时 Redis 本身异常（与“租约已不属于自己”的 -1 区分）。 */
    public static final long RENEW_FAILED_REDIS_ERROR = -2L;

    /** 只有当前租约仍属于本 attempt 时才续期并重设 TTL。 */
    private static final DefaultRedisScript<Long> RENEW_LEASE_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('get', KEYS[1])\n" +
            "if not current then return 0 end\n" +
            "local ok, decoded = pcall(cjson.decode, current)\n" +
            "if not ok or type(decoded) ~= 'table' then return 0 end\n" +
            "if tostring(decoded['attemptUuid']) ~= ARGV[1] then return 0 end\n" +
            "redis.call('set', KEYS[1], ARGV[2], 'PX', ARGV[3])\n" +
            "return 1",
            Long.class);

    /** 只有当前租约仍属于本 attempt 时才删除。 */
    private static final DefaultRedisScript<Long> DELETE_LEASE_IF_OWNED_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('get', KEYS[1])\n" +
            "if not current then return 0 end\n" +
            "local ok, decoded = pcall(cjson.decode, current)\n" +
            "if not ok or type(decoded) ~= 'table' then return 0 end\n" +
            "if tostring(decoded['attemptUuid']) ~= ARGV[1] then return 0 end\n" +
            "redis.call('del', KEYS[1])\n" +
            "return 1",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final String instanceId;

    public FetchTaskLeaseManager(StringRedisTemplate redisTemplate, FetchJobsConfig fetchJobsConfig) {
        this.redisTemplate = redisTemplate;
        String base = fetchJobsConfig == null ? null : fetchJobsConfig.getInstanceId();
        if (base == null || base.isBlank()) {
            base = "unknown";
        }
        String random8 = String.format("%08x", ThreadLocalRandom.current().nextInt());
        this.instanceId = base + "#" + random8;
    }

    /** 本进程的租约实例编号：{@code <instanceId>#<随机 8 位十六进制>}。 */
    public String getInstanceId() {
        return instanceId;
    }

    public String leaseKey(String taskUuid) {
        return LEASE_KEY_PREFIX + taskUuid;
    }

    public String cancelKey(String taskUuid) {
        return CANCEL_KEY_PREFIX + taskUuid;
    }

    /**
     * 写入租约（SET key value PX ttl*1000）。
     *
     * @return 成功的租约到期时间（epoch 毫秒）；Redis 写入失败返回 -1
     */
    public long writeLease(String taskUuid, String attemptUuid, Integer attemptNo, int ttlSeconds) {
        if (taskUuid == null || taskUuid.isBlank() || attemptUuid == null || attemptUuid.isBlank()) {
            return -1L;
        }
        long expiresAt = System.currentTimeMillis() + ttlSeconds * 1000L;
        String value = buildLeaseValue(expiresAt, attemptUuid, attemptNo);
        try {
            // 用毫秒 TTL，RedisTemplate 会生成 PX 参数，与契约的 SET ... PX ttl*1000 一致
            redisTemplate.opsForValue().set(leaseKey(taskUuid), value, ttlSeconds * 1000L, TimeUnit.MILLISECONDS);
            return expiresAt;
        } catch (Exception e) {
            log.error("写入任务租约失败 taskUuid={} attemptUuid={}", taskUuid, attemptUuid, e);
            return -1L;
        }
    }

    /**
     * 续租约：先用 Lua 确认 Redis 里的当前租约 attemptUuid 是本尝试，匹配才重设 TTL。
     *
     * @return 续期成功返回新的 expiresAt；租约丢失/被别的尝试占用返回 -1；
     *         Redis 本身异常返回 {@link #RENEW_FAILED_REDIS_ERROR}（调用方下一轮重试）
     */
    public long renewLease(String taskUuid, String attemptUuid, Integer attemptNo, int ttlSeconds) {
        if (taskUuid == null || taskUuid.isBlank() || attemptUuid == null || attemptUuid.isBlank()) {
            return -1L;
        }
        long expiresAt = System.currentTimeMillis() + ttlSeconds * 1000L;
        String value = buildLeaseValue(expiresAt, attemptUuid, attemptNo);
        try {
            Long result = redisTemplate.execute(
                    RENEW_LEASE_SCRIPT,
                    Collections.singletonList(leaseKey(taskUuid)),
                    attemptUuid,
                    value,
                    String.valueOf(ttlSeconds * 1000L));
            return result != null && result == 1L ? expiresAt : -1L;
        } catch (Exception e) {
            log.warn("续期任务租约失败 taskUuid={} attemptUuid={}: {}", taskUuid, attemptUuid, e.getMessage());
            return RENEW_FAILED_REDIS_ERROR;
        }
    }

    /** 只在租约键仍属于本 attempt 时删除它（任务结束/被取消时清理）。 */
    public void deleteLeaseIfOwned(String taskUuid, String attemptUuid) {
        if (taskUuid == null || taskUuid.isBlank() || attemptUuid == null || attemptUuid.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(
                    DELETE_LEASE_IF_OWNED_SCRIPT,
                    Collections.singletonList(leaseKey(taskUuid)),
                    attemptUuid);
        } catch (Exception e) {
            log.warn("清理任务租约失败 taskUuid={} attemptUuid={}: {}", taskUuid, attemptUuid, e.getMessage());
        }
    }

    /** 读取并解析当前租约；不存在或解析失败返回 null。Redis 异常返回 null。 */
    public LeaseInfo readLease(String taskUuid) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return null;
        }
        try {
            String value = redisTemplate.opsForValue().get(leaseKey(taskUuid));
            if (value == null || value.isBlank()) {
                return null;
            }
            JSONObject json = JSONObject.parseObject(value);
            if (json == null) {
                return null;
            }
            return new LeaseInfo(
                    json.getString("instanceId"),
                    json.getLongValue("expiresAt"),
                    json.getString("attemptUuid"),
                    json.getInteger("attemptNo"));
        } catch (Exception e) {
            log.warn("读取任务租约失败 taskUuid={}: {}", taskUuid, e.getMessage());
            return null;
        }
    }

    /**
     * 读取取消标志，归一化为 {@code FORCE} / {@code GRACEFUL}；不存在或 Redis 异常返回 null。
     * 遇到无法识别的非空值按 GRACEFUL 处理，宁停不误跑。
     */
    public String readCancelFlag(String taskUuid) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return null;
        }
        try {
            String value = redisTemplate.opsForValue().get(cancelKey(taskUuid));
            if (value == null || value.isBlank()) {
                return null;
            }
            String normalized = value.trim().toUpperCase();
            if (CANCEL_MODE_FORCE.equals(normalized)) {
                return CANCEL_MODE_FORCE;
            }
            return CANCEL_MODE_GRACEFUL;
        } catch (Exception e) {
            log.warn("读取任务取消标志失败 taskUuid={}: {}", taskUuid, e.getMessage());
            return null;
        }
    }

    String buildLeaseValue(long expiresAt, String attemptUuid, Integer attemptNo) {
        JSONObject json = new JSONObject();
        json.put("instanceId", instanceId);
        json.put("expiresAt", expiresAt);
        json.put("attemptUuid", attemptUuid);
        json.put("attemptNo", attemptNo);
        return json.toJSONString();
    }

    /** 租约值解析结果。 */
    public record LeaseInfo(String instanceId, long expiresAt, String attemptUuid, Integer attemptNo) {
    }
}
