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
            assertEquals("daily", request.getRequestUrl().queryParameter("resampleFreq"));
        }
    }

    @Test
    void getNewsUsesPublishedDateWindowAndOffset() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200).setBody("[]"));
            server.start();
            TiingoSettings settings = TiingoTestSupport.settings("secret-token", server);
            TiingoClient client = new TiingoClient(
                    TiingoTestSupport.restClient(server),
                    settings,
                    TiingoTestSupport.limiter(TiingoTestSupport.clock("2024-07-03T20:15:00Z")));
            client.getNews(1000, 15000, null, LocalDate.of(2024, 7, 4), null);
            RecordedRequest request = server.takeRequest();
            assertEquals("/tiingo/news", request.getRequestUrl().encodedPath());
            assertEquals("crawlDate", request.getRequestUrl().queryParameter("sortBy"));
            assertEquals("2024-07-04", request.getRequestUrl().queryParameter("endDate"));
            assertEquals("15000", request.getRequestUrl().queryParameter("offset"));
            assertEquals("2010-01-01", request.getRequestUrl().queryParameter("startDate"));
        }
    }

    @Test
    void priceNewsAndCorporateQueriesUse2010FloorAsTotalGuard() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            for (int i = 0; i < 6; i++) {
                server.enqueue(new MockResponse().setResponseCode(200).setBody("[]"));
            }
            server.start();
            TiingoSettings settings = TiingoTestSupport.settings("secret-token", server);
            TiingoClient client = new TiingoClient(
                    TiingoTestSupport.restClient(server),
                    settings,
                    TiingoTestSupport.limiter(TiingoTestSupport.clock("2024-07-03T20:15:00Z")));
            LocalDate end = LocalDate.of(2024, 7, 3);
            client.getDailyPrices("AAPL", LocalDate.of(2000, 1, 1), end, null);
            client.getDailyPrices("AAPL", null, end, null);
            client.getDailyPrices("AAPL", LocalDate.of(2015, 1, 1), end, null);
            client.getNews(1000, 0, LocalDate.of(2005, 1, 1), end, null);
            client.getTickerSplits("AAPL", LocalDate.of(2000, 1, 1), end, null);
            client.getTickerDistributions("AAPL", LocalDate.of(2000, 1, 1), end, null);

            assertEquals("2010-01-01", server.takeRequest().getRequestUrl().queryParameter("startDate"));
            assertEquals("2010-01-01", server.takeRequest().getRequestUrl().queryParameter("startDate"));
            assertEquals("2015-01-01", server.takeRequest().getRequestUrl().queryParameter("startDate"));
            assertEquals("2010-01-01", server.takeRequest().getRequestUrl().queryParameter("startDate"));
            assertEquals("2010-01-01", server.takeRequest().getRequestUrl().queryParameter("startExDate"));
            assertEquals("2010-01-01", server.takeRequest().getRequestUrl().queryParameter("startExDate"));
        }
    }

    @Test
    void corporateActionsUseOfficialBatchAndTickerPaths() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200).setBody("[]"));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("[]"));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("[]"));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("[]"));
            server.start();
            TiingoSettings settings = TiingoTestSupport.settings("secret-token", server);
            TiingoClient client = new TiingoClient(
                    TiingoTestSupport.restClient(server),
                    settings,
                    TiingoTestSupport.limiter(TiingoTestSupport.clock("2024-07-03T20:15:00Z")));
            LocalDate day = LocalDate.of(2024, 7, 3);
            client.getSplitsByExDate(day, null);
            client.getDistributionsByExDate(day, null);
            client.getTickerSplits("AAPL", day, day, null);
            client.getTickerDistributions("AAPL", day, day, null);
            RecordedRequest splits = server.takeRequest();
            RecordedRequest distributions = server.takeRequest();
            RecordedRequest tickerSplits = server.takeRequest();
            RecordedRequest tickerDist = server.takeRequest();
            assertEquals("/tiingo/corporate-actions/splits", splits.getRequestUrl().encodedPath());
            assertEquals("2024-07-03", splits.getRequestUrl().queryParameter("exDate"));
            assertEquals("/tiingo/corporate-actions/distributions", distributions.getRequestUrl().encodedPath());
            assertEquals("2024-07-03", distributions.getRequestUrl().queryParameter("exDate"));
            assertEquals("/tiingo/corporate-actions/AAPL/splits", tickerSplits.getRequestUrl().encodedPath());
            assertEquals("2024-07-03", tickerSplits.getRequestUrl().queryParameter("startExDate"));
            assertEquals("2024-07-03", tickerSplits.getRequestUrl().queryParameter("endExDate"));
            assertEquals("/tiingo/corporate-actions/AAPL/distributions", tickerDist.getRequestUrl().encodedPath());
            assertEquals("2024-07-03", tickerDist.getRequestUrl().queryParameter("startExDate"));
        }
    }
}
