package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.OffExchangeAssetService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;
import world.willfrog.alphafrogmicro.domestic.fetch.config.FetchJobsConfig;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.calendar.TradeCalendarDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.crypto.CryptoDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.fx.FxDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsCorporateActionDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.rag.UsMarketNewsDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.rag.UsMarketNews;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TiingoUsMarketFetchJobTest {

    @Test
    void emptyTokenSkipsWindowWithoutHttp() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            Fixture fx = fixture(server, "", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            assertEquals(0, fx.job.runWindow1(TiingoFetchParams.scheduled()));
            assertEquals(0, server.getRequestCount());
        }
    }

    @Test
    void window1FiltersExchangesKeepsVolumeZeroAndDoesNotCallMetaForEveryTicker() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(dispatcher(403, 404));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());

            fx.job.runWindow1(new TiingoFetchParams(LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 3), null));

            List<String> stockCodes = fx.stockInfos.stream().map(UsStockInfo::getTsCode).toList();
            assertTrue(stockCodes.contains("AAPL.US"));
            assertTrue(stockCodes.contains("SPY.US"));
            assertTrue(stockCodes.contains("BRK-A.US"));
            assertTrue(stockCodes.contains("ZERO.US"));
            assertFalse(stockCodes.stream().anyMatch(c -> c.contains("000001") || c.contains("ABCD")));
            assertEquals(List.of("VFINX.US"), fx.fundInfos.stream().map(UsFundInfo::getTsCode).toList());

            assertTrue(fx.stockDailies.stream().anyMatch(d ->
                    "ZERO.US".equals(d.getTsCode()) && d.getVolume() != null && d.getVolume() == 0L));

            List<String> paths = takePaths(server);
            assertTrue(paths.stream().anyMatch(p -> p.contains("/tiingo/daily/BRK-A/prices")));
            assertFalse(paths.stream().anyMatch(p -> p.equals("/tiingo/daily/AAPL")
                    || p.equals("/tiingo/daily/ZERO")
                    || p.equals("/tiingo/daily/BRK-A")));
            verify(fx.fxDailyDao, never()).upsert(any());
            verify(fx.corpDao, never()).upsert(any());
        }
    }

    @Test
    void probe403DoesNotBlockStockWindow() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(dispatcher(403, 404));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.probe.refresh();
            assertFalse(fx.probe.isFxEnabled());
            assertFalse(fx.probe.isCorporateActionsEnabled());
            fx.job.runWindow1(new TiingoFetchParams(LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 3), "AAPL.US"));
            assertTrue(fx.stockDailies.stream().anyMatch(d -> "AAPL.US".equals(d.getTsCode())));
        }
    }

    @Test
    void backfillResumeDoesNotRedownloadCompletedSegment() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(dispatcher(200, 200));
            server.start();
            Clock clock = TiingoTestSupport.clock("2024-07-03T20:20:00-04:00");
            Fixture fx = fixture(server, "token", clock);
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.cursorDao.upsert("daily:AAPL.US", "2014-12-31");

            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2019, 12, 31), "AAPL.US"));

            List<String> urls = takeUrls(server);
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/AAPL/prices")
                    && u.contains("startDate=2015-01-01")));
            assertFalse(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/AAPL/prices")
                    && u.contains("startDate=2010-01-01")
                    && u.contains("endDate=2014-12-31")));
            assertEquals("2019-12-31", fx.cursorDao.snapshot().get("daily:AAPL.US"));
        }
    }

    @Test
    void window2NewsUppercasesAndAdvancesCursorOnlyAfterAllPages() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(dispatcher(403, 404));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());
            fx.probe.refresh();
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertFalse(fx.news.isEmpty());
            assertTrue(fx.news.get(0).getTickersJson().contains("BRK-A"));
            assertTrue(fx.news.get(0).getTickersJson().contains("AAPL"));
            assertEquals("2024-01-01T12:05:00Z", fx.cursorDao.snapshot().get("news:crawlDate"));
            verify(fx.fxDailyDao, never()).upsert(any());
            verify(fx.corpDao, never()).upsert(any());
        }
    }

    private static Dispatcher dispatcher(int fxStatus, int splitsStatus) {
        return new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getRequestUrl().encodedPath();
                String full = request.getRequestUrl().toString();
                if (path.contains("supported_tickers")) {
                    Buffer body = new Buffer();
                    body.write(TiingoTestSupport.zipCsv(TiingoTestSupport.sampleUniverseCsv()));
                    return new MockResponse().setResponseCode(200).setBody(body);
                }
                if (path.contains("/tiingo/fx/usdcny/prices") && full.contains("2020-01-02")) {
                    return new MockResponse().setResponseCode(fxStatus).setBody("[]");
                }
                if (path.contains("/tiingo/corporate-actions/splits") && full.contains("2020-08-31")) {
                    return new MockResponse().setResponseCode(splitsStatus).setBody("[]");
                }
                if (path.contains("/tiingo/daily/SPY/prices")) {
                    return json(TiingoTestSupport.spyBarsCoveringHolidays());
                }
                if (path.contains("/tiingo/daily/ZERO/prices")) {
                    return json(TiingoTestSupport.dailyBar("2024-07-03", 0));
                }
                if (path.contains("/tiingo/daily/") && path.endsWith("/prices")) {
                    return json(TiingoTestSupport.dailyBar("2024-07-03", 100));
                }
                if (path.equals("/tiingo/news")) {
                    return json("""
                            [{"id":11,"title":"t","url":"u","description":"d","source":"reuters.com",
                              "tickers":["aapl","brk.a"],"tags":["Earnings"],
                              "publishedDate":"2024-01-01T12:00:00.000Z","crawlDate":"2024-01-01T12:05:00.000Z"}]
                            """);
                }
                if (path.contains("/tiingo/crypto/prices")) {
                    return json("""
                            [{"ticker":"btcusd","baseCurrency":"btc","quoteCurrency":"usd","priceData":[
                              {"date":"2024-07-03T00:00:00.000Z","open":1,"high":1,"low":1,"close":1,"volume":1.5,"volumeNotional":1.5,"tradesDone":2}
                            ]}]
                            """);
                }
                return new MockResponse().setResponseCode(404).setBody("missing " + path);
            }
        };
    }

    private static MockResponse json(String body) {
        return new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body);
    }

    private static List<String> takePaths(MockWebServer server) throws InterruptedException {
        List<String> paths = new ArrayList<>();
        while (server.getRequestCount() > paths.size()) {
            paths.add(server.takeRequest().getRequestUrl().encodedPath());
        }
        return paths;
    }

    private static List<String> takeUrls(MockWebServer server) throws InterruptedException {
        List<String> urls = new ArrayList<>();
        while (server.getRequestCount() > urls.size()) {
            urls.add(server.takeRequest().getRequestUrl().toString());
        }
        return urls;
    }

    private static Fixture fixture(MockWebServer server, String token, Clock clock) {
        TiingoSettings settings = TiingoTestSupport.settings(token, server);
        TiingoRateLimiter limiter = TiingoTestSupport.limiter(clock);
        TiingoClient client = new TiingoClient(TiingoTestSupport.restClient(server), settings, limiter);
        TiingoTestSupport.MemoryCursorDao cursorDao = new TiingoTestSupport.MemoryCursorDao();
        TiingoCursorStore cursors = new TiingoCursorStore(cursorDao);
        TiingoAvailabilityProbe probe = new TiingoAvailabilityProbe(settings, limiter, TiingoTestSupport.restClient(server));
        UsStockInfoDao stockInfoDao = mock(UsStockInfoDao.class);
        UsStockDailyDao stockDailyDao = mock(UsStockDailyDao.class);
        UsFundInfoDao fundInfoDao = mock(UsFundInfoDao.class);
        UsFundNavDao fundNavDao = mock(UsFundNavDao.class);
        TradeCalendarDao calendarDao = mock(TradeCalendarDao.class);
        FxDailyDao fxDailyDao = mock(FxDailyDao.class);
        CryptoDailyDao cryptoDailyDao = mock(CryptoDailyDao.class);
        UsCorporateActionDao corpDao = mock(UsCorporateActionDao.class);
        UsMarketNewsDao newsDao = mock(UsMarketNewsDao.class);
        List<UsStockInfo> stockInfos = new CopyOnWriteArrayList<>();
        List<UsFundInfo> fundInfos = new CopyOnWriteArrayList<>();
        List<UsStockDaily> stockDailies = new CopyOnWriteArrayList<>();
        List<UsMarketNews> news = new CopyOnWriteArrayList<>();
        when(stockInfoDao.upsert(any())).thenAnswer(inv -> {
            stockInfos.add(inv.getArgument(0));
            return 1;
        });
        when(fundInfoDao.upsert(any())).thenAnswer(inv -> {
            fundInfos.add(inv.getArgument(0));
            return 1;
        });
        when(stockDailyDao.upsert(any())).thenAnswer(inv -> {
            stockDailies.add(inv.getArgument(0));
            return 1;
        });
        when(newsDao.upsert(any())).thenAnswer(inv -> {
            news.add(inv.getArgument(0));
            return 1;
        });
        when(calendarDao.upsertTradeCalendar(any())).thenReturn(1);
        when(fundNavDao.upsert(any())).thenReturn(1);
        when(cryptoDailyDao.upsert(any())).thenReturn(1);
        @SuppressWarnings("unchecked")
        ObjectProvider<OnExchangeAssetCoreService> stocks = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<OffExchangeAssetService> funds = mock(ObjectProvider.class);
        when(stocks.getIfAvailable()).thenReturn(null);
        when(funds.getIfAvailable()).thenReturn(null);
        TiingoIndexSyncClient sync = new TiingoIndexSyncClient(stocks, funds, Runnable::run);
        TiingoUsMarketFetchJob job = new TiingoUsMarketFetchJob(
                settings, client, new TiingoRetryPolicy(d -> {
        }), cursors, probe, limiter, new FetchJobsConfig(),
                stockInfoDao, stockDailyDao, fundInfoDao, fundNavDao, calendarDao,
                fxDailyDao, cryptoDailyDao, corpDao, newsDao, sync, clock);
        return new Fixture(job, probe, stockInfoDao, fundInfoDao, stockInfos, fundInfos, stockDailies,
                news, fxDailyDao, corpDao, cursors, cursorDao);
    }

    private record Fixture(
            TiingoUsMarketFetchJob job,
            TiingoAvailabilityProbe probe,
            UsStockInfoDao stockInfoDao,
            UsFundInfoDao fundInfoDao,
            List<UsStockInfo> stockInfos,
            List<UsFundInfo> fundInfos,
            List<UsStockDaily> stockDailies,
            List<UsMarketNews> news,
            FxDailyDao fxDailyDao,
            UsCorporateActionDao corpDao,
            TiingoCursorStore cursors,
            TiingoTestSupport.MemoryCursorDao cursorDao
    ) {
    }
}
