package world.willfrog.alphafrogmicro.common.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;

/**
 * 配置加载状态上报工具。
 *
 * <p>各服务的本地配置 loader 用自己保存的原始加载字节（{@code loadedConfigBytes}）
 * 周期性续期 Redis 副本状态键。间隔必须短于 30 秒，不要再读磁盘。
 * 配置推送成功时立刻写一次；进程停机时删除。Finance 通道不上报。</p>
 */
@Slf4j
public final class ConfigLoadStateReporter {

    private ConfigLoadStateReporter() {
    }

    public static void report(StringRedisTemplate redisTemplate,
                              String serviceName,
                              String instanceId,
                              String dataId,
                              String configPath,
                              byte[] contentBytes) {
        if (redisTemplate == null || isBlank(serviceName) || isBlank(instanceId)
                || isBlank(dataId) || contentBytes == null || contentBytes.length == 0) {
            return;
        }
        try {
            String md5 = ConfigJsonCanonicalizer.md5Hex(contentBytes);
            String safePath = configPath == null ? "" : escapeJson(configPath);
            String key = stateKey(serviceName, instanceId, dataId);
            String value = String.format(
                    "{\"md5\":\"%s\",\"loadedAt\":\"%s\",\"configPath\":\"%s\"}",
                    md5, Instant.now(), safePath);
            redisTemplate.opsForValue().set(key, value, Duration.ofSeconds(30));
        } catch (Exception e) {
            log.warn("[ConfigLoadStateReporter] 配置状态上报失败 dataId={}", dataId, e);
        }
    }

    public static void clear(StringRedisTemplate redisTemplate,
                             String serviceName,
                             String instanceId,
                             String dataId) {
        if (redisTemplate == null || isBlank(serviceName) || isBlank(instanceId) || isBlank(dataId)) {
            return;
        }
        try {
            redisTemplate.delete(stateKey(serviceName, instanceId, dataId));
        } catch (Exception e) {
            log.warn("[ConfigLoadStateReporter] 配置状态删除失败 dataId={}", dataId, e);
        }
    }

    private static String stateKey(String serviceName, String instanceId, String dataId) {
        return String.format("config:state:%s:%s:%s", serviceName, instanceId, dataId);
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
