package world.willfrog.alphafrogmicro.frontend.service.agent;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunResultMessage;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunResultRequest;
import world.willfrog.alphafrogmicro.common.agent.AgentRunTerminalStatus;

import java.util.concurrent.ConcurrentHashMap;

@Service
@Slf4j
public class AgentRunResultCacheService {

    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    /**
     * 按（用户，运行）维护缓存清理序号。追问受理等主动失效会递增对应序号；
     * 失效前发起的上游查询返回旧终态后，携带旧序号写入的条目不会被命中，避免把上一轮结果重新写回缓存。
     */
    private final ConcurrentHashMap<String, Long> invalidationSequences = new ConcurrentHashMap<>();

    @DubboReference(group = "langchain", check = false)
    private AgentDubboService agentDubboService;

    @Value("${agent.run-result.cache-ttl-seconds:30}")
    private long cacheTtlSeconds;

    /** Role is an explicit part of both the upstream authorization request and the cache key. */
    public AgentRunResultMessage getRunResult(String userId, String runId, boolean isAdmin) {
        if (userId == null || userId.isBlank() || runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("userId and runId are required");
        }
        long ttlMs = Math.max(1L, cacheTtlSeconds) * 1000L;
        long now = System.currentTimeMillis();
        long sequence = invalidationSequences.getOrDefault(pairKey(userId, runId), 0L);
        String key = cacheKey(userId, runId, isAdmin);
        CacheEntry hit = cache.get(key);
        if (hit != null && hit.expiresAtMs() > now && hit.sequence() == sequence) {
            return hit.result();
        }
        AgentRunResultMessage result = agentDubboService.getResult(
                GetAgentRunResultRequest.newBuilder()
                        .setUserId(userId)
                        .setId(runId)
                        .setIsAdmin(isAdmin)
                        .build()
        );
        // 只有终态结果才写缓存：追问受理后运行重新进入执行，返回的非终态结果不写缓存，避免影响状态同步。
        // 写入携带本次查询开始时读到的清理序号，失效前发起的查询不能把旧结果写回缓存。
        if (result != null && AgentRunTerminalStatus.isTerminal(result.getStatus())) {
            cache.put(key, new CacheEntry(result, now + ttlMs, sequence));
        }
        return result;
    }

    /**
     * 清除指定用户与运行在普通用户、管理员两个角色视角下的缓存结果。
     *
     * <p>追问成功受理、运行重新启动后调用；被拒绝的追问不调用，旧终态结果仍然有效。</p>
     */
    public void invalidateRunResult(String userId, String runId) {
        if (userId == null || userId.isBlank() || runId == null || runId.isBlank()) {
            return;
        }
        invalidationSequences.merge(pairKey(userId, runId), 1L, Long::sum);
        cache.remove(cacheKey(userId, runId, false));
        cache.remove(cacheKey(userId, runId, true));
    }

    void clearForTest() {
        cache.clear();
        invalidationSequences.clear();
    }

    private static String cacheKey(String userId, String runId, boolean isAdmin) {
        return userId + ":" + runId + ":" + isAdmin;
    }

    private static String pairKey(String userId, String runId) {
        return userId + ":" + runId;
    }

    private record CacheEntry(AgentRunResultMessage result, long expiresAtMs, long sequence) {
    }
}
