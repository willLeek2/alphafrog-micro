package world.willfrog.agentlangchain.form;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.form.SkillCatalogDigestProvider;
import world.willfrog.agentlangchain.gateway.LaneScopeGateway;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.alphafrogmicro.sandbox.idl.GetSkillCatalogDigestReply;
import world.willfrog.alphafrogmicro.sandbox.idl.GetSkillCatalogDigestRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;

/**
 * 技能目录摘要提供者实现：经 Dubbo 调沙箱网关的 {@code getSkillCatalogDigest}（走 archive 超时档），
 * 结果（包括不可用原因）缓存 60 秒，避免每次使用上报都触发目录遍历。
 *
 * <p>使用上报在自有线程池里执行，线程上没有入站泳道上下文，因此按调用方传入的泳道标签
 * 经 {@link LaneScopeGateway} 设置本次出站调用的流量范围，请求才会落到对应泳道的沙箱网关；
 * 缓存条目按泳道区分。</p>
 *
 * <p>调用失败、返回为空、带错误码、技能根未配置或摘要为空时都返回
 * {@link Digest#unavailable(String)}，不抛异常，不阻断使用上报。</p>
 */
@Service
public class DubboSkillCatalogDigestProvider implements SkillCatalogDigestProvider {

    private static final Logger log = LoggerFactory.getLogger(DubboSkillCatalogDigestProvider.class);

    static final long CACHE_TTL_MILLIS = 60_000L;

    @DubboReference(
            timeout = 2_100_000,
            retries = 0,
            methods = {
                    @org.apache.dubbo.config.annotation.Method(
                            name = "getSkillCatalogDigest", timeout = 610_000, retries = 0)
            })
    private PythonSandboxService pythonSandboxService;

    private final AtomicReference<CachedDigest> cache = new AtomicReference<>();
    private volatile LongSupplier clock = System::currentTimeMillis;

    @Override
    public Digest currentDigest(String laneTag) {
        String scope = LaneContext.toOfficialDubboTag(laneTag);
        long now = clock.getAsLong();
        CachedDigest cached = cache.get();
        if (cached != null && Objects.equals(cached.laneTag(), scope) && cached.expiresAtMillis() > now) {
            return cached.digest();
        }
        Digest fresh = fetch(laneTag);
        cache.set(new CachedDigest(scope, fresh, now + CACHE_TTL_MILLIS));
        return fresh;
    }

    private Digest fetch(String laneTag) {
        if (pythonSandboxService == null) {
            return Digest.unavailable("沙箱客户端未装配");
        }
        try {
            GetSkillCatalogDigestReply reply = LaneScopeGateway.call(laneTag,
                    () -> pythonSandboxService.getSkillCatalogDigest(
                            GetSkillCatalogDigestRequest.newBuilder().build()));
            if (reply == null) {
                return Digest.unavailable("沙箱没有返回技能目录摘要");
            }
            if (reply.hasError()) {
                String code = reply.getError().getCode();
                String message = reply.getError().getMessage();
                String detail = message == null || message.isBlank() ? code : message;
                log.warn("读取技能目录摘要失败: code={}, message={}", code, message);
                return Digest.unavailable("技能目录摘要获取失败：" + (detail == null ? "" : detail));
            }
            if (!reply.getConfigured()) {
                return Digest.unavailable("技能根未配置");
            }
            if (reply.getDigest() == null || reply.getDigest().isBlank()) {
                return Digest.unavailable("技能目录摘要为空");
            }
            return Digest.available(reply.getDigest());
        } catch (RuntimeException failure) {
            log.warn("调用沙箱读取技能目录摘要异常: {}", failure.getMessage());
            return Digest.unavailable("技能目录摘要获取异常：" + failure.getMessage());
        }
    }

    void setClock(LongSupplier clock) {
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    void clearCache() {
        cache.set(null);
    }

    private record CachedDigest(String laneTag, Digest digest, long expiresAtMillis) {
    }
}
