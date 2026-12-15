package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoClientPathTest {

    @Test
    void brkDotARequestsHyphenPathAndTokenHeader() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200).setBody("[]"));
            server.start();
            TiingoSettings settings = TiingoTestSupport.settings("secret-token", server);
            TiingoClient client = new TiingoClient(
                    TiingoTestSupport.restClient(server),
                    settings,
                    TiingoTestSupport.limiter(TiingoTestSupport.clock("2024-07-03T20:15:00Z")));
            String ticker = TiingoTsCodeNormalizer.toTiingoUsTicker("BRK.A");
            client.getDailyPrices(ticker, LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 3), null);
            RecordedRequest request = server.takeRequest();
            assertEquals("/tiingo/daily/BRK-A/prices", request.getRequestUrl().encodedPath());
            assertEquals("Token secret-token", request.getHeader("Authorization"));
            assertTrue(request.getRequestUrl().queryParameter("startDate").equals("2024-07-03"));
        }
    }
}
