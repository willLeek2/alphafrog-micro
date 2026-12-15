package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoAvailabilityProbeTest {

    @Test
    void emptyTokenSkipsAndDoesNotFail() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            TiingoSettings settings = TiingoTestSupport.settings("", server);
            TiingoAvailabilityProbe probe = new TiingoAvailabilityProbe(
                    settings,
                    TiingoTestSupport.limiter(TiingoTestSupport.clock("2024-07-03T20:15:00Z")),
                    TiingoTestSupport.restClient(server));
            probe.refresh();
            assertFalse(probe.isFxEnabled());
            assertFalse(probe.isCorporateActionsEnabled());
            assertTrue(probe.hasProbed());
            assertEquals(0, server.getRequestCount());
        }
    }

    @Test
    void forbiddenAndNotFoundDisableFxAndCorpActions() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(403).setBody("no fx"));
            server.enqueue(new MockResponse().setResponseCode(404).setBody("no splits"));
            server.start();
            TiingoSettings settings = TiingoTestSupport.settings("token", server);
            TiingoAvailabilityProbe probe = new TiingoAvailabilityProbe(
                    settings,
                    TiingoTestSupport.limiter(TiingoTestSupport.clock("2024-07-03T20:15:00Z")),
                    TiingoTestSupport.restClient(server));
            probe.refresh();
            assertFalse(probe.isFxEnabled());
            assertFalse(probe.isCorporateActionsEnabled());
        }
    }
}
