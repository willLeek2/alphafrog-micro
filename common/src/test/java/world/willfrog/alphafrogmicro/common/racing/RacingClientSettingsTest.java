package world.willfrog.alphafrogmicro.common.racing;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.willfrog.racing.idl.TargetIdentity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RacingClientSettingsTest {
    private static final String GENERATION = "gen-" + "a".repeat(64);

    @Test
    void targetRequiresSevenRacingVariablesAndKeepsEmptyRouteTag() {
        Map<String, String> properties = completeSettings();
        properties.put("RACING_TARGET_ROUTE_TAG", "");
        RacingClientSettings settings = new RacingClientSettings(properties::get);
        TargetIdentity target = settings.target();
        assertEquals("beta", target.getEnvironment());
        assertEquals("platform-1", target.getTargetScopeInstanceId());
        assertEquals("", target.getTargetRouteTag());
        assertEquals("racing", target.getTargetDeploymentId());
        assertEquals(GENERATION, target.getExpectedTargetGenerationId());
        assertEquals(GENERATION, settings.callerGenerationId());
        assertEquals("lane-1", settings.ownScopeInstanceId());
    }

    @Test
    void ownRouteTagAllowsEmptyLaneTagWhenTrafficScopeIsBlank() {
        Map<String, String> properties = completeSettings();
        properties.put("AF_LANE_TRAFFIC_SCOPE_ID", "");
        properties.put("AF_LANE_TAG", "");
        RacingClientSettings settings = new RacingClientSettings(properties::get);
        assertEquals("", settings.ownRouteTag());
    }

    @Test
    void ownRouteTagPrefersTrafficScopeId() {
        Map<String, String> properties = completeSettings();
        properties.put("AF_LANE_TRAFFIC_SCOPE_ID", "lane-a");
        properties.put("AF_LANE_TAG", "");
        assertEquals("lane-a", new RacingClientSettings(properties::get).ownRouteTag());
    }

    @Test
    void missingRacingVariableReturnsScopeUnavailable() {
        for (String key : new String[] {
                "RACING_ENVIRONMENT", "RACING_TARGET_CREATION_ID", "RACING_TARGET_ROUTE_TAG",
                "RACING_TARGET_DEPLOYMENT_ID", "RACING_TARGET_GENERATION_ID",
                "RACING_SERVICE_KEY_ID", "RACING_SERVICE_TOKEN"}) {
            Map<String, String> properties = completeSettings();
            properties.remove(key);
            RacingClientSettings settings = new RacingClientSettings(properties::get);
            RacingCallException failure = assertThrows(RacingCallException.class, () -> {
                settings.target();
                settings.credentials();
            });
            assertEquals("SCOPE_UNAVAILABLE", failure.error().getCode());
            assertEquals("实验平台调用配置缺失或格式错误：" + key, failure.error().getMessage());
        }
    }

    @Test
    void missingCallerGenerationReturnsScopeUnavailable() {
        Map<String, String> properties = completeSettings();
        properties.remove("AF_DEPLOYMENT_GENERATION_ID");
        RacingClientSettings settings = new RacingClientSettings(properties::get);
        RacingCallException failure = assertThrows(RacingCallException.class, settings::callerGenerationId);
        assertEquals("SCOPE_UNAVAILABLE", failure.error().getCode());
        assertEquals("实验平台调用配置缺失或格式错误：AF_DEPLOYMENT_GENERATION_ID", failure.error().getMessage());
    }

    @Test
    void routeTagRejectsLeadingOrTrailingWhitespace() {
        Map<String, String> properties = completeSettings();
        properties.put("RACING_TARGET_ROUTE_TAG", " main-beta");
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> new RacingClientSettings(properties::get).target());
        assertEquals("SCOPE_UNAVAILABLE", failure.error().getCode());
    }

    @Test
    void blankEnvironmentIsRejected() {
        Map<String, String> properties = completeSettings();
        properties.put("RACING_ENVIRONMENT", "");
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> new RacingClientSettings(properties::get).target());
        assertEquals("SCOPE_UNAVAILABLE", failure.error().getCode());
    }

    private static Map<String, String> completeSettings() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("RACING_ENVIRONMENT", "beta");
        properties.put("RACING_TARGET_CREATION_ID", "platform-1");
        properties.put("RACING_TARGET_ROUTE_TAG", "main-beta");
        properties.put("RACING_TARGET_DEPLOYMENT_ID", "racing");
        properties.put("RACING_TARGET_GENERATION_ID", GENERATION);
        properties.put("AF_DEPLOYMENT_GENERATION_ID", GENERATION);
        properties.put("RACING_SERVICE_KEY_ID", "key-1");
        properties.put("RACING_SERVICE_TOKEN", "token-1");
        properties.put("AF_LANE_CREATION_ID", "lane-1");
        properties.put("AF_LANE_TAG", "main-beta");
        return properties;
    }
}
