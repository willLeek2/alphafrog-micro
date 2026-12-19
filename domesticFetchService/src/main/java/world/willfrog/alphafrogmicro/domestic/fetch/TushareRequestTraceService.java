package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSON;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 收集并暂存单个叶子任务向 TuShare 发送的所有 HTTP 请求体（脱敏后保存）。
 * <p>任务成功时丢弃；任务失败或超限时写入 Redis 键 {@code fetch:task:debug:<taskUuid>}，
 * 保留时长、最多条数、最大体积从 {@code AdminFetchConfig.current()} 读取（默认 12 小时 / 100 条 / 256KB），
 * 条数与体积先到先停：达到上限后新请求不再收集，已收集的保留。</p>
 */
@Service
@Slf4j
public class TushareRequestTraceService {

    private static final String KEY_PREFIX = "fetch:task:debug:";

    private static final class Holder {
        final List<String> requests = new ArrayList<>();
        long bytes = 0L;
    }

    private static final ThreadLocal<Holder> REQUESTS_HOLDER = ThreadLocal.withInitial(Holder::new);

    private final StringRedisTemplate redisTemplate;
    private final AdminFetchConfig adminFetchConfig;

    public TushareRequestTraceService(StringRedisTemplate redisTemplate, AdminFetchConfig adminFetchConfig) {
        this.redisTemplate = redisTemplate;
        this.adminFetchConfig = adminFetchConfig;
    }

    private AdminFetchSettings settings() {
        if (adminFetchConfig == null) {
            return AdminFetchSettings.defaults();
        }
        try {
            AdminFetchSettings current = adminFetchConfig.current();
            return current != null ? current : AdminFetchSettings.defaults();
        } catch (Exception e) {
            log.warn("读取 admin-fetch 配置失败，调试请求上限使用默认值: {}", e.getMessage());
            return AdminFetchSettings.defaults();
        }
    }

    public void start(String taskUuid) {
        REQUESTS_HOLDER.remove();
    }

    /**
     * 记录一条发往 TuShare 的请求体。先脱敏再按配置的条数/字节上限做「先到先停」。
     */
    public void record(String requestBody) {
        if (requestBody == null || requestBody.isBlank()) {
            return;
        }
        Holder holder = REQUESTS_HOLDER.get();
        AdminFetchSettings settings = settings();
        int maxEntries = Math.max(1, (int) settings.debugRequestMaxEntries());
        long maxBytes = Math.max(1L, (long) settings.debugRequestMaxBytes());

        if (holder.requests.size() >= maxEntries) {
            log.debug("失败调试请求已达条数上限 {}，丢弃后续请求", maxEntries);
            return;
        }
        String redacted = FetchRedaction.redact(requestBody);
        long size = redacted.getBytes(StandardCharsets.UTF_8).length;
        if (holder.bytes + size > maxBytes) {
            log.warn("失败调试请求已达体积上限 {} 字节（已收集 {} 条 / {} 字节），停止收集后续请求",
                    maxBytes, holder.requests.size(), holder.bytes);
            return;
        }
        holder.requests.add(redacted);
        holder.bytes += size;
    }

    /**
     * 任务失败或超限时把收集到的请求体写入 Redis。TTL 取当前配置的 debug_request_ttl_hours。
     */
    public void persistOnFailure(String taskUuid) {
        Holder holder = REQUESTS_HOLDER.get();
        if (holder == null || holder.requests.isEmpty()) {
            return;
        }
        try {
            AdminFetchSettings settings = settings();
            long ttlHours = Math.max(1L, (long) settings.debugRequestTtlHours());
            String value = JSON.toJSONString(holder.requests);
            String key = KEY_PREFIX + taskUuid;
            redisTemplate.opsForValue().set(key, value, ttlHours, TimeUnit.HOURS);
            log.debug("已暂存 {} 条调试请求到 Redis，taskUuid={} ttlHours={}", holder.requests.size(), taskUuid, ttlHours);
        } catch (Exception e) {
            log.error("暂存调试请求到 Redis 失败，taskUuid={}", taskUuid, e);
        }
    }

    public void clear() {
        REQUESTS_HOLDER.remove();
    }
}
