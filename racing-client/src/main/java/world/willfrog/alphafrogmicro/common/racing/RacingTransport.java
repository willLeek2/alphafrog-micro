package world.willfrog.alphafrogmicro.common.racing;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.apache.dubbo.rpc.RpcContext;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.racing.idl.RacingService;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.RuntimeIdentity;
import world.willfrog.racing.idl.TargetIdentity;

/** 只在本次平台调用期间使用目标路由，完成或失败后恢复原上下文。 */
public final class RacingTransport {
    public static final String KEY_ID_ATTACHMENT = "racing.service-key-id";
    public static final String TOKEN_ATTACHMENT = "racing.service-token";
    private static final String FORCE_TAG_ATTACHMENT = "dubbo.force.tag";

    private final RacingService service;
    private final RacingClientSettings settings;

    public RacingTransport(RacingService service, RacingClientSettings settings) {
        this.service = Objects.requireNonNull(service);
        this.settings = Objects.requireNonNull(settings);
    }

    /** 回调使用当前配置的目标构造请求；身份读取器先保留业务错误并核对回执完整。 */
    public <T> T call(RuntimeCallContext context,
                      BiFunction<RacingService, RuntimeCallContext, T> invocation,
                      Function<T, RuntimeIdentity> identityReader) {
        Objects.requireNonNull(context);
        Objects.requireNonNull(invocation);
        Objects.requireNonNull(identityReader);
        TargetIdentity configured = settings.target();
        requireSameLogicalTarget(context.getTarget(), configured);
        RuntimeCallContext current = context.toBuilder().setTarget(configured)
                .setCallerGenerationId(settings.callerGenerationId()).build();
        RacingClientSettings.Credentials credentials = settings.credentials();
        String previousScope = LaneContext.trafficScopeId();
        String previousKey = attachment(KEY_ID_ATTACHMENT);
        String previousToken = attachment(TOKEN_ATTACHMENT);
        String previousForce = attachment(FORCE_TAG_ATTACHMENT);
        try {
            LaneContext.setTrafficScopeId(configured.getTargetRouteTag());
            setAttachment(KEY_ID_ATTACHMENT, credentials.keyId());
            setAttachment(TOKEN_ATTACHMENT, credentials.token());
            setAttachment(FORCE_TAG_ATTACHMENT, LaneContext.officialDubboTag() == null ? null : "true");
            T reply = invocation.apply(service, current);
            Objects.requireNonNull(identityReader.apply(reply));
            return reply;
        } finally {
            LaneContext.restore(previousScope);
            setAttachment(KEY_ID_ATTACHMENT, previousKey);
            setAttachment(TOKEN_ATTACHMENT, previousToken);
            setAttachment(FORCE_TAG_ATTACHMENT, previousForce);
        }
    }

    private static void requireSameLogicalTarget(TargetIdentity saved, TargetIdentity configured) {
        if (!saved.getEnvironment().equals(configured.getEnvironment())
                || !saved.getTargetScopeInstanceId().equals(configured.getTargetScopeInstanceId())
                || !saved.getTargetRouteTag().equals(configured.getTargetRouteTag())) {
            throw RacingCallException.failure("SCOPE_MISMATCH", "根运行保存的平台目标与当前部署映射不一致");
        }
    }

    /**
     * 不要求 {@code RuntimeCallContext} 的调用重载：按当前部署配置目标构造请求，沿用同一通道的
     * 凭据附件、泳道流量范围与 {@code dubbo.force.tag} 设置并在 finally 恢复。
     *
     * <p>没有保存的运行目标可比，不做目标一致性比较；环境与泳道实例编号由 Racing 服务端按授权记录校验。
     * {@code replyChecker} 在返回前检查应答（例如业务错误上抛、缺少分页按可重试读取失败抛出）。</p>
     */
    public <T> T callForConfiguredTarget(Function<RacingService, T> invocation, Consumer<T> replyChecker) {
        Objects.requireNonNull(invocation);
        TargetIdentity configured = settings.target();
        RacingClientSettings.Credentials credentials = settings.credentials();
        String previousScope = LaneContext.trafficScopeId();
        String previousKey = attachment(KEY_ID_ATTACHMENT);
        String previousToken = attachment(TOKEN_ATTACHMENT);
        String previousForce = attachment(FORCE_TAG_ATTACHMENT);
        try {
            LaneContext.setTrafficScopeId(configured.getTargetRouteTag());
            setAttachment(KEY_ID_ATTACHMENT, credentials.keyId());
            setAttachment(TOKEN_ATTACHMENT, credentials.token());
            setAttachment(FORCE_TAG_ATTACHMENT, LaneContext.officialDubboTag() == null ? null : "true");
            T reply = invocation.apply(service);
            if (replyChecker != null) {
                replyChecker.accept(reply);
            }
            return reply;
        } finally {
            LaneContext.restore(previousScope);
            setAttachment(KEY_ID_ATTACHMENT, previousKey);
            setAttachment(TOKEN_ATTACHMENT, previousToken);
            setAttachment(FORCE_TAG_ATTACHMENT, previousForce);
        }
    }

    private static String attachment(String key) {
        return RpcContext.getClientAttachment().getAttachment(key);
    }

    private static void setAttachment(String key, String value) {
        if (value == null) RpcContext.getClientAttachment().removeAttachment(key);
        else RpcContext.getClientAttachment().setAttachment(key, value);
    }
}
