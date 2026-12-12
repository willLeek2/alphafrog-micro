package world.willfrog.alphafrogmicro.frontend.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

class FrontendDubboProviderTagTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "main-beta", " stable ", "stable"})
    void blankAndMainScopesDoNotPublishATag(String raw) {
        assertNull(FrontendDubboProviderTag.officialTag(raw));
    }

    @Test
    void laneScopePublishesTheTrimmedTag() {
        assertEquals("lane-a", FrontendDubboProviderTag.officialTag(" lane-a "));
    }

    @Test
    void processorWritesTheTagOnlyForALane() {
        MockEnvironment lane = new MockEnvironment();
        lane.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "lane-a");
        new FrontendDubboProviderTagEnvironmentPostProcessor()
                .postProcessEnvironment(lane, new SpringApplication());
        assertEquals("lane-a", lane.getProperty(FrontendDubboProviderTag.PROPERTY));

        MockEnvironment stable = new MockEnvironment();
        stable.setProperty("AF_LANE_TRAFFIC_SCOPE_ID", "stable");
        new FrontendDubboProviderTagEnvironmentPostProcessor()
                .postProcessEnvironment(stable, new SpringApplication());
        assertNull(stable.getProperty(FrontendDubboProviderTag.PROPERTY));
        assertFalse(stable.getPropertySources().contains(
                FrontendDubboProviderTagEnvironmentPostProcessor.SOURCE_NAME));
    }

    @Test
    void websitePortStays8090AndSessionProtocolListensOn50063() throws Exception {
        String yaml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertTrue(yaml.contains("port: 8090"));
        assertTrue(yaml.contains("name: tri"));
        assertTrue(yaml.contains("port: 50063"));
        assertFalse(yaml.contains("registration:"));
    }
}
