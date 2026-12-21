package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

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
            Logger logger = (Logger) LoggerFactory.getLogger(TiingoAvailabilityProbe.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            try {
                probe.refresh();
                assertFalse(probe.isFxEnabled());
                assertFalse(probe.isCorporateActionsEnabled());
                assertEquals(2, server.getRequestCount());
                assertTrue(appender.list.stream().anyMatch(event ->
                        event.getFormattedMessage().contains("外汇日线")
                                && event.getFormattedMessage().contains("403")
                                && event.getFormattedMessage().contains("已禁用该子项")));
                assertTrue(appender.list.stream().anyMatch(event ->
                        event.getFormattedMessage().contains("公司行为")
                                && event.getFormattedMessage().contains("404")
                                && event.getFormattedMessage().contains("已禁用该子项")));
            } finally {
                logger.detachAppender(appender);
            }
        }
    }

    @Test
    void unauthorizedDisablesFxWithWarnLog() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(401).setBody("no token"));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("[]"));
            server.start();
            TiingoSettings settings = TiingoTestSupport.settings("token", server);
            TiingoAvailabilityProbe probe = new TiingoAvailabilityProbe(
                    settings,
                    TiingoTestSupport.limiter(TiingoTestSupport.clock("2024-07-03T20:15:00Z")),
                    TiingoTestSupport.restClient(server));
            Logger logger = (Logger) LoggerFactory.getLogger(TiingoAvailabilityProbe.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            try {
                probe.refresh();
                assertFalse(probe.isFxEnabled());
                assertTrue(probe.isCorporateActionsEnabled());
                assertTrue(appender.list.stream().anyMatch(event ->
                        event.getFormattedMessage().contains("外汇日线")
                                && event.getFormattedMessage().contains("401")));
            } finally {
                logger.detachAppender(appender);
            }
        }
    }
}
