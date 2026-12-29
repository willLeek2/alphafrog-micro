package world.willfrog.alphafrogmicro.common.racing;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.racing.idl.RacingService;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.RuntimeIdentity;
import world.willfrog.racing.idl.TargetIdentity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class RacingTransportTest {
    private static final String GENERATION_A = "gen-" + "a".repeat(64);
    private static final String GENERATION_B = "gen-" + "b".repeat(64);

    @AfterEach
    void restoreLane() {
        LaneContext.clear();
    }

    @Test
    void callReplacesTargetWithSettingsAndIgnoresReplyDeploymentAndGeneration() {
        RacingClientSettings settings = new RacingClientSettings(completeSettings()::get);
        RacingTransport transport = new RacingTransport(mock(RacingService.class), settings);
        RuntimeCallContext saved = context("racing-old", GENERATION_B);
        AtomicReference<RuntimeCallContext> sent = new AtomicReference<>();
        RuntimeIdentity actual = RuntimeIdentity.newBuilder()
                .setEnvironment("beta").setScopeInstanceId("platform-1").setRouteTag("main-beta")
                .setDeploymentId("platform-now").setActualTargetGenerationId(GENERATION_B).build();

        String reply = transport.call(saved, (service, current) -> {
            sent.set(current);
            return "ok";
        }, ignored -> actual);

        assertEquals("ok", reply);
        assertEquals(settings.target(), sent.get().getTarget());
        assertEquals(GENERATION_A, sent.get().getCallerGenerationId());
        assertEquals("racing", sent.get().getTarget().getTargetDeploymentId());
        assertEquals(GENERATION_A, sent.get().getTarget().getExpectedTargetGenerationId());
    }

    @Test
    void callRejectsEnvironmentPlatformOrRouteMismatch() {
        RacingTransport transport = new RacingTransport(mock(RacingService.class),
                new RacingClientSettings(completeSettings()::get));
        RuntimeIdentity actual = RuntimeIdentity.newBuilder()
                .setEnvironment("beta").setScopeInstanceId("platform-1").setRouteTag("main-beta").build();
        assertEquals("SCOPE_MISMATCH", mismatchCode(transport, context("racing", GENERATION_A).toBuilder()
                .setTarget(target("prod", "platform-1", "main-beta", "racing", GENERATION_A)).build(), actual));
        assertEquals("SCOPE_MISMATCH", mismatchCode(transport, context("racing", GENERATION_A).toBuilder()
                .setTarget(target("beta", "platform-2", "main-beta", "racing", GENERATION_A)).build(), actual));
        assertEquals("SCOPE_MISMATCH", mismatchCode(transport, context("racing", GENERATION_A).toBuilder()
                .setTarget(target("beta", "platform-1", "lane-a", "racing", GENERATION_A)).build(), actual));
    }

    @Test
    void callStillRequiresRacingVariablesAndCallerGeneration() {
        Map<String, String> properties = completeSettings();
        properties.remove("RACING_SERVICE_TOKEN");
        RacingTransport transport = new RacingTransport(mock(RacingService.class),
                new RacingClientSettings(properties::get));
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> transport.call(context("racing", GENERATION_A), (service, current) -> "ok",
                        ignored -> RuntimeIdentity.getDefaultInstance()));
        assertEquals("SCOPE_UNAVAILABLE", failure.error().getCode());
    }

    @Test
    void identityReaderFailureIsKept() {
        RacingTransport transport = new RacingTransport(mock(RacingService.class),
                new RacingClientSettings(completeSettings()::get));
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> transport.call(context("racing", GENERATION_A), (service, current) -> "ok",
                        ignored -> {
                            throw RacingCallException.failure("FORBIDDEN", "平台拒绝");
                        }));
        assertEquals("FORBIDDEN", failure.error().getCode());
    }

    @Test
    void callForConfiguredTargetSetsLaneAndCredentialsThenRestores() {
        LaneContext.setTrafficScopeId("lane-before");
        RacingClientSettings settings = new RacingClientSettings(completeSettings()::get);
        RacingTransport transport = new RacingTransport(mock(RacingService.class), settings);
        AtomicReference<String> scopeDuring = new AtomicReference<>();
        AtomicReference<String> keyDuring = new AtomicReference<>();
        AtomicReference<String> tokenDuring = new AtomicReference<>();
        String reply = transport.callForConfiguredTarget(service -> {
            scopeDuring.set(LaneContext.trafficScopeId());
            keyDuring.set(org.apache.dubbo.rpc.RpcContext.getClientAttachment()
                    .getAttachment(RacingTransport.KEY_ID_ATTACHMENT));
            tokenDuring.set(org.apache.dubbo.rpc.RpcContext.getClientAttachment()
                    .getAttachment(RacingTransport.TOKEN_ATTACHMENT));
            return "ok";
        }, ignored -> { });
        assertEquals("ok", reply);
        assertEquals("main-beta", scopeDuring.get());
        assertEquals("key-1", keyDuring.get());
        assertEquals("token-1", tokenDuring.get());
        assertEquals("lane-before", LaneContext.trafficScopeId());
    }

    @Test
    void callForConfiguredTargetChecksReplyAndRestoresContext() {
        LaneContext.setTrafficScopeId("lane-before");
        RacingTransport transport = new RacingTransport(mock(RacingService.class),
                new RacingClientSettings(completeSettings()::get));
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> transport.callForConfiguredTarget(service -> "ok", ignored -> {
                    assertEquals("main-beta", LaneContext.trafficScopeId());
                    throw RacingCallException.failure("FORBIDDEN", "平台拒绝");
                }));
        assertEquals("FORBIDDEN", failure.error().getCode());
        assertEquals("lane-before", LaneContext.trafficScopeId());
    }

    @Test
    void callForConfiguredTargetRequiresConfiguredSettings() {
        Map<String, String> properties = completeSettings();
        properties.remove("RACING_TARGET_CREATION_ID");
        RacingTransport transport = new RacingTransport(mock(RacingService.class),
                new RacingClientSettings(properties::get));
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> transport.callForConfiguredTarget(service -> "ok", ignored -> { }));
        assertEquals("SCOPE_UNAVAILABLE", failure.error().getCode());
    }

    private static String mismatchCode(RacingTransport transport, RuntimeCallContext context, RuntimeIdentity actual) {
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> transport.call(context, (service, current) -> "ok", ignored -> actual));
        return failure.error().getCode();
    }

    private static RuntimeCallContext context(String deploymentId, String generationId) {
        return RuntimeCallContext.newBuilder()
                .setRoot(RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                        .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1"))
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setCurrentRunId("root-1").setOperationId("prepare:root-1")
                .setCallerGenerationId(generationId).build();
    }

    private static TargetIdentity target(String environment, String instanceId, String routeTag,
                                         String deploymentId, String generationId) {
        return TargetIdentity.newBuilder().setEnvironment(environment).setTargetScopeInstanceId(instanceId)
                .setTargetRouteTag(routeTag).setTargetDeploymentId(deploymentId)
                .setExpectedTargetGenerationId(generationId).build();
    }

    private static Map<String, String> completeSettings() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("RACING_ENVIRONMENT", "beta");
        properties.put("RACING_TARGET_CREATION_ID", "platform-1");
        properties.put("RACING_TARGET_ROUTE_TAG", "main-beta");
        properties.put("RACING_TARGET_DEPLOYMENT_ID", "racing");
        properties.put("RACING_TARGET_GENERATION_ID", GENERATION_A);
        properties.put("AF_DEPLOYMENT_GENERATION_ID", GENERATION_A);
        properties.put("RACING_SERVICE_KEY_ID", "key-1");
        properties.put("RACING_SERVICE_TOKEN", "token-1");
        return properties;
    }
}
