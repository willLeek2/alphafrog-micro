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
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.calendar.TradeCalendar;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.fx.FxDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.rag.UsMarketNews;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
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

            List<String> urls = takeUrls(server);
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/BRK-A/prices")));
            assertFalse(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/AAPL?") && !u.contains("/prices")));
            assertFalse(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/OLD/prices")));
            long aaplToday = urls.stream()
                    .filter(u -> u.contains("/tiingo/daily/AAPL/prices")
                            && u.contains("startDate=2024-07-03")
                            && u.contains("endDate=2024-07-03"))
                    .count();
            assertEquals(1, aaplToday);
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
            long aaplPriceCalls = urls.stream().filter(u -> u.contains("/tiingo/daily/AAPL/prices")).count();
            assertEquals(1, aaplPriceCalls);
        }
    }

    @Test
    void inactiveZipRowIsWrittenToInfoButNotFetched() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(dispatcher(403, 404));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 3), null));
            assertTrue(fx.stockInfos.stream().anyMatch(s -> "OLD.US".equals(s.getTsCode())));
            List<String> urls = takeUrls(server);
            assertFalse(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/OLD/prices")));
        }
    }

    @Test
    void spyCalendarEmptyResponseDoesNotWriteClosedOrAdvance() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(spyCalendarDispatcher(json("[]"), json(spyBarsAt("2014-12-26"))));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31), "SPY.US"));
            assertTrue(fx.calendars.isEmpty());
            assertFalse(fx.cursorDao.snapshot().containsKey("calendar:SPY.US"));
        }
    }

    @Test
    void spyCalendarPartialResponseDoesNotWriteClosedOrAdvance() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(spyCalendarDispatcher(json(spyBarsAt("2010-01-04")), json(spyBarsAt("2014-12-26"))));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31), "SPY.US"));
            assertTrue(fx.calendars.isEmpty());
            assertFalse(fx.cursorDao.snapshot().containsKey("calendar:SPY.US"));
        }
    }

    @Test
    void spyCalendarFullCoverageWritesOpenAndClosedDays() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(spyCalendarDispatcher(json(spyBarsAt("2014-12-26", "2014-12-29", "2014-12-30", "2014-12-31")), json("[]")));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31), "SPY.US"));
            assertFalse(fx.calendars.isEmpty());
            assertEquals("2014-12-31", fx.cursorDao.snapshot().get("calendar:SPY.US"));
            long closedTs = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 27));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == closedTs && row.getIsOpen() == 0));
        }
    }

    @Test
    void spyCalendarKeepsPreviousOpenAcrossFiveYearSegmentAndDailyIncrement() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getRequestUrl().encodedPath();
                    String full = request.getRequestUrl().toString();
                    if (path.contains("supported_tickers")) {
                        Buffer body = new Buffer();
                        body.write(TiingoTestSupport.zipCsv(TiingoTestSupport.sampleUniverseCsv()));
                        return new MockResponse().setResponseCode(200).setBody(body);
                    }
                    if (path.contains("/tiingo/daily/SPY/prices") && full.contains("startDate=2010-01-01")) {
                        return json(spyBarsAt("2014-12-31"));
                    }
                    if (path.contains("/tiingo/daily/SPY/prices") && full.contains("startDate=2015-01-01")) {
                        return json(spyBarsAt("2015-01-02"));
                    }
                    if (path.contains("/tiingo/daily/SPY/prices") && full.contains("startDate=2024-07-03")) {
                        return json(spyBarsAt("2024-07-03"));
                    }
                    if (path.contains("/tiingo/daily/") && path.endsWith("/prices")) {
                        return json(TiingoTestSupport.dailyBar("2024-07-03", 100));
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2015, 1, 2), "SPY.US"));
            long jan2 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2015, 1, 2));
            long dec31 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 31));
            TradeCalendar jan2Nyse = fx.calendars.stream()
                    .filter(row -> "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == jan2)
                    .findFirst()
                    .orElseThrow();
            assertEquals(dec31, jan2Nyse.getPreTradeDateTimestamp());

            fx.cursorDao.upsert("calendar:SPY.US", "2024-07-02");
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 3), "SPY.US"));
            long todayTs = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2024, 7, 3));
            TradeCalendar today = fx.calendars.stream()
                    .filter(row -> "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == todayTs)
                    .findFirst()
                    .orElseThrow();
            assertEquals(jan2, today.getPreTradeDateTimestamp());
        }
    }

    @Test
    void newsFullFifteenPagesAdvancesOffsetThenCompletesOnShortPage() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            java.util.concurrent.atomic.AtomicInteger newsCalls = new java.util.concurrent.atomic.AtomicInteger();
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getRequestUrl().encodedPath();
                    if (path.contains("supported_tickers")) {
                        Buffer body = new Buffer();
                        body.write(TiingoTestSupport.zipCsv(TiingoTestSupport.sampleUniverseCsv()));
                        return new MockResponse().setResponseCode(200).setBody(body);
                    }
                    if (path.equals("/tiingo/news")) {
                        int call = newsCalls.incrementAndGet();
                        if (call <= TiingoUsMarketFetchJob.NEWS_MAX_PAGES) {
                            return json(newsPage(TiingoUsMarketFetchJob.NEWS_PAGE_LIMIT, "2024-02-01T00:00:00.000Z"));
                        }
                        return json("[]");
                    }
                    if (path.contains("/tiingo/fx/") || path.contains("/tiingo/corporate-actions/")
                            || path.contains("/tiingo/crypto/prices") || path.contains("/tiingo/daily/")) {
                        return json("[]");
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("15000", fx.cursorDao.snapshot().get("news:offset"));
            assertEquals("2024-02-01T00:00:00Z", fx.cursorDao.snapshot().get("news:crawlDate"));
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("0", fx.cursorDao.snapshot().get("news:offset"));
            assertEquals("2024-02-01T00:00:00Z", fx.cursorDao.snapshot().get("news:crawlDate"));
            List<String> urls = takeUrls(server);
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/news") && u.contains("offset=15000")));
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/news") && u.contains("startDate=2024-02-01")));
        }
    }

    @Test
    void newsBadRecordDoesNotTreatFullPageAsLast() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            java.util.concurrent.atomic.AtomicInteger newsCalls = new java.util.concurrent.atomic.AtomicInteger();
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getRequestUrl().encodedPath();
                    if (path.contains("supported_tickers")) {
                        Buffer body = new Buffer();
                        body.write(TiingoTestSupport.zipCsv(TiingoTestSupport.sampleUniverseCsv()));
                        return new MockResponse().setResponseCode(200).setBody(body);
                    }
                    if (path.equals("/tiingo/news")) {
                        int call = newsCalls.incrementAndGet();
                        if (call == 1) {
                            return json(newsPageWithOneBadRecord(TiingoUsMarketFetchJob.NEWS_PAGE_LIMIT,
                                    "2024-02-01T00:00:00.000Z"));
                        }
                        return json(newsPage(1, "2024-02-02T00:00:00.000Z"));
                    }
                    if (path.contains("/tiingo/fx/") || path.contains("/tiingo/corporate-actions/")
                            || path.contains("/tiingo/crypto/prices") || path.contains("/tiingo/daily/")) {
                        return json("[]");
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals(2, newsCalls.get());
            assertEquals("2024-02-02T00:00:00Z", fx.cursorDao.snapshot().get("news:crawlDate"));
            assertEquals("0", fx.cursorDao.snapshot().get("news:offset"));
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
            List<String> newsUrls = takeUrls(server);
            assertTrue(newsUrls.stream().anyMatch(u -> u.contains("/tiingo/news")));
            verify(fx.fxDailyDao, never()).upsert(any());
            verify(fx.corpDao, never()).upsert(any());
        }
    }

    @Test
    void hourBudgetSleepsThenContinuesRemainingTickers() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(dispatcher(403, 404));
            server.start();
            java.util.concurrent.atomic.AtomicReference<java.time.Instant> now =
                    new java.util.concurrent.atomic.AtomicReference<>(
                            java.time.Instant.parse("2024-07-03T20:20:00-04:00"));
            Clock clock = new Clock() {
                @Override
                public java.time.ZoneId getZone() {
                    return TiingoTestSupport.NY;
                }

                @Override
                public Clock withZone(java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public java.time.Instant instant() {
                    return now.get();
                }
            };
            java.util.concurrent.atomic.AtomicInteger sleeps = new java.util.concurrent.atomic.AtomicInteger();
            TiingoRateLimiter limiter = new TiingoRateLimiter(null, clock, duration -> {
                sleeps.incrementAndGet();
                now.set(now.get().plus(duration));
            }, 3, 85000, TiingoRateLimiter.DAILY_BYTE_CAP, TiingoRateLimiter.MONTHLY_BYTE_CAP);
            Fixture fx = fixture(server, "token", clock, limiter);
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 3), null));
            assertTrue(sleeps.get() >= 1);
            List<String> codes = fx.stockDailies.stream().map(UsStockDaily::getTsCode).toList();
            assertTrue(codes.contains("AAPL.US"));
            assertTrue(codes.contains("SPY.US"));
            assertTrue(codes.contains("BRK-A.US"));
            assertTrue(codes.contains("ZERO.US"));
        }
    }

    @Test
    void emptyFundNavDoesNotAdvanceCursorSoNextWindowRetriesSameDay() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(emptyPriceDispatcher());
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            UsFundInfo fund = new UsFundInfo();
            fund.setTsCode("VFINX.US");
            fund.setTicker("VFINX");
            fund.setIsActive(true);
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenAnswer(inv ->
                    ((Integer) inv.getArgument(0)) == 0 ? List.of(fund) : List.of());
            fx.job.runWindow2(new TiingoFetchParams(LocalDate.of(2024, 7, 4), LocalDate.of(2024, 7, 4), "VFINX.US"));
            assertFalse(fx.cursorDao.snapshot().containsKey("nav:VFINX.US"));
            fx.job.runWindow2(new TiingoFetchParams(LocalDate.of(2024, 7, 4), LocalDate.of(2024, 7, 4), "VFINX.US"));
            List<String> urls = takeUrls(server);
            long fundCalls = urls.stream().filter(u -> u.contains("/tiingo/daily/VFINX/prices")).count();
            assertEquals(2, fundCalls);
        }
    }

    @Test
    void emptyStockFxCryptoDoNotAdvanceCursors() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(emptyPriceDispatcher());
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 3), "AAPL.US"));
            assertFalse(fx.cursorDao.snapshot().containsKey("daily:AAPL.US"));

            Fixture fx2 = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx2.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());
            fx2.probe.refresh();
            fx2.job.runWindow2(new TiingoFetchParams(LocalDate.of(2024, 7, 4), LocalDate.of(2024, 7, 4), null));
            assertFalse("2024-07-04".equals(fx2.cursorDao.snapshot().get("daily:USDCNY.FX")));
            assertFalse("2024-07-04".equals(fx2.cursorDao.snapshot().get("daily:BTCUSD.CRYPTO")));
        }
    }

    @Test
    void emptyHistoryIsNotRefetchedTheNextDay() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            java.util.concurrent.atomic.AtomicInteger aaplHistory = new java.util.concurrent.atomic.AtomicInteger();
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getRequestUrl().encodedPath();
                    String full = request.getRequestUrl().toString();
                    if (path.contains("supported_tickers")) {
                        Buffer body = new Buffer();
                        body.write(TiingoTestSupport.zipCsv(TiingoTestSupport.sampleUniverseCsv()));
                        return new MockResponse().setResponseCode(200).setBody(body);
                    }
                    if (path.contains("/tiingo/daily/AAPL/prices") && full.contains("startDate=2010-01-01")) {
                        aaplHistory.incrementAndGet();
                        return json("[]");
                    }
                    if (path.contains("/tiingo/daily/SPY/prices")) {
                        return json(spyBarsAt("2024-07-03"));
                    }
                    if (path.contains("/tiingo/daily/") && path.endsWith("/prices")) {
                        return json("[]");
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Fixture day1 = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(day1.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(day1.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            day1.job.runWindow1(new TiingoFetchParams(LocalDate.of(2010, 1, 1), LocalDate.of(2024, 7, 3), "AAPL.US"));
            assertTrue(aaplHistory.get() >= 1);
            String cursorAfterDay1 = day1.cursorDao.snapshot().get("daily:AAPL.US");
            assertEquals("2024-07-02", cursorAfterDay1);

            Fixture day2 = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T20:20:00-04:00"));
            day2.cursorDao.upsert("daily:AAPL.US", cursorAfterDay1);
            when(day2.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(day2.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            int historyBeforeDay2 = aaplHistory.get();
            day2.job.runWindow1(new TiingoFetchParams(LocalDate.of(2010, 1, 1), LocalDate.of(2024, 7, 4), "AAPL.US"));
            assertEquals(historyBeforeDay2, aaplHistory.get());
        }
    }

    @Test
    void fxIntradayBarIsNotSavedAsFinalClose() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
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
                        return json("[]");
                    }
                    if (path.contains("/tiingo/fx/usdcny/prices")) {
                        return json("""
                                [{"date":"2024-07-03T00:00:00.000Z","open":1,"high":1,"low":1,"close":1},
                                 {"date":"2024-07-04T00:00:00.000Z","open":2,"high":2,"low":2,"close":2}]
                                """);
                    }
                    if (path.contains("/tiingo/corporate-actions/") || path.contains("/tiingo/crypto/prices")
                            || path.contains("/tiingo/daily/") || path.equals("/tiingo/news")) {
                        return json("[]");
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());
            fx.probe.refresh();
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            org.mockito.ArgumentCaptor<FxDaily> captor = org.mockito.ArgumentCaptor.forClass(FxDaily.class);
            verify(fx.fxDailyDao, org.mockito.Mockito.atLeastOnce()).upsert(captor.capture());
            assertTrue(captor.getAllValues().stream().noneMatch(row ->
                    row.getTradeDate() != null && row.getTradeDate().equals(LocalDate.of(2024, 7, 4))));
            assertEquals("2024-07-03", fx.cursorDao.snapshot().get("daily:USDCNY.FX"));
        }
    }

    @Test
    void deferredTickerIsRetriedAfterNextWindowClearsMark() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            java.util.concurrent.atomic.AtomicInteger aaplPrices = new java.util.concurrent.atomic.AtomicInteger();
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getRequestUrl().encodedPath();
                    if (path.contains("supported_tickers")) {
                        Buffer body = new Buffer();
                        body.write(TiingoTestSupport.zipCsv(TiingoTestSupport.sampleUniverseCsv()));
                        return new MockResponse().setResponseCode(200).setBody(body);
                    }
                    if (path.contains("/tiingo/daily/AAPL/prices")) {
                        aaplPrices.incrementAndGet();
                        return new MockResponse().setResponseCode(429).setBody("slow");
                    }
                    if (path.contains("/tiingo/daily/SPY/prices")) {
                        return json(TiingoTestSupport.spyBarsCoveringHolidays());
                    }
                    if (path.contains("/tiingo/daily/") && path.endsWith("/prices")) {
                        return json(TiingoTestSupport.dailyBar("2024-07-03", 100));
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Clock clock = TiingoTestSupport.clock("2024-07-03T20:20:00-04:00");
            Fixture fx = fixture(server, "token", clock);
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            Instant hardStop = TiingoWindowDeadlines.hardStop(clock, TiingoWindow.WINDOW1);
            fx.retryPolicy.markDeferred("AAPL");
            fx.job.runWindow1(new TiingoFetchParams(LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 3), "AAPL.US"));
            assertTrue(aaplPrices.get() >= 1);
            assertTrue(hardStop.isAfter(clock.instant()));
        }
    }

    private static Dispatcher emptyPriceDispatcher() {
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
                    return new MockResponse().setResponseCode(200).setBody("[]");
                }
                if (path.contains("/tiingo/corporate-actions/splits") && full.contains("2020-08-31")) {
                    return new MockResponse().setResponseCode(404).setBody("[]");
                }
                if (path.contains("/tiingo/daily/SPY/prices") && full.contains("startDate=2010-01-01")) {
                    return json(TiingoTestSupport.spyBarsCoveringHolidays());
                }
                if (path.contains("/tiingo/daily/") && path.endsWith("/prices")) {
                    return json("[]");
                }
                if (path.equals("/tiingo/news")) {
                    return json("""
                            [{"id":11,"title":"t","url":"u","description":"d","source":"reuters.com",
                              "tickers":["aapl"],"tags":[],
                              "publishedDate":"2024-01-01T12:00:00.000Z","crawlDate":"2024-01-01T12:05:00.000Z"}]
                            """);
                }
                if (path.contains("/tiingo/fx/") || path.contains("/tiingo/crypto/prices")) {
                    return json("[]");
                }
                return new MockResponse().setResponseCode(404).setBody("missing " + path);
            }
        };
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
        return fixture(server, token, clock, TiingoTestSupport.limiter(clock));
    }

    private static Fixture fixture(MockWebServer server, String token, Clock clock, TiingoRateLimiter limiter) {
        TiingoSettings settings = TiingoTestSupport.settings(token, server);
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
        List<TradeCalendar> calendars = new CopyOnWriteArrayList<>();
        when(calendarDao.upsertTradeCalendar(any())).thenAnswer(inv -> {
            calendars.add(inv.getArgument(0));
            return 1;
        });
        when(calendarDao.getActualPreviousTradingDayTimestamp(anyString(), anyLong())).thenAnswer(inv -> {
            long ts = inv.getArgument(1);
            Long prev = null;
            for (TradeCalendar row : calendars) {
                if ("NYSE".equals(row.getExchange())
                        && row.getIsOpen() == 1
                        && row.getCalDateTimestamp() != null
                        && row.getCalDateTimestamp() < ts) {
                    if (prev == null || row.getCalDateTimestamp() > prev) {
                        prev = row.getCalDateTimestamp();
                    }
                }
            }
            return prev;
        });
        when(fundNavDao.upsert(any())).thenReturn(1);
        when(cryptoDailyDao.upsert(any())).thenReturn(1);
        @SuppressWarnings("unchecked")
        ObjectProvider<OnExchangeAssetCoreService> stocks = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<OffExchangeAssetService> funds = mock(ObjectProvider.class);
        when(stocks.getIfAvailable()).thenReturn(null);
        when(funds.getIfAvailable()).thenReturn(null);
        TiingoIndexSyncClient sync = new TiingoIndexSyncClient(stocks, funds, Runnable::run);
        TiingoRetryPolicy retryPolicy = new TiingoRetryPolicy(d -> {
        }, clock);
        TiingoUsMarketFetchJob job = new TiingoUsMarketFetchJob(
                settings, client, retryPolicy, cursors, probe, limiter, new FetchJobsConfig(),
                stockInfoDao, stockDailyDao, fundInfoDao, fundNavDao, calendarDao,
                fxDailyDao, cryptoDailyDao, corpDao, newsDao, sync, clock);
        return new Fixture(job, probe, stockInfoDao, fundInfoDao, stockInfos, fundInfos, stockDailies,
                news, fxDailyDao, corpDao, cursors, cursorDao, calendars, sync, retryPolicy);
    }

    private static Dispatcher spyCalendarDispatcher(MockResponse firstSegment, MockResponse laterSegments) {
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
                if (path.contains("/tiingo/daily/SPY/prices") && full.contains("startDate=2010-01-01")) {
                    return firstSegment;
                }
                if (path.contains("/tiingo/daily/SPY/prices")) {
                    return laterSegments;
                }
                if (path.contains("/tiingo/daily/") && path.endsWith("/prices")) {
                    return json(TiingoTestSupport.dailyBar("2024-07-03", 100));
                }
                return new MockResponse().setResponseCode(404).setBody("missing");
            }
        };
    }

    private static String spyBarsAt(String... dates) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < dates.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append("{\"date\":\"").append(dates[i])
                    .append("T00:00:00.000Z\",\"close\":1,\"high\":1,\"low\":1,\"open\":1,\"volume\":1,")
                    .append("\"adjClose\":1,\"adjHigh\":1,\"adjLow\":1,\"adjOpen\":1,\"adjVolume\":1,")
                    .append("\"divCash\":0,\"splitFactor\":1}");
        }
        return builder.append(']').toString();
    }

    private static String newsPageWithOneBadRecord(int count, String crawlDate) {
        StringBuilder builder = new StringBuilder("[");
        builder.append("{\"title\":\"bad\"}");
        for (int i = 1; i < count; i++) {
            builder.append(",{\"id\":").append(i + 1)
                    .append(",\"title\":\"t\",\"url\":\"u\",\"description\":\"d\",\"source\":\"reuters.com\",")
                    .append("\"tickers\":[\"AAPL\"],\"tags\":[],\"publishedDate\":\"")
                    .append(crawlDate).append("\",\"crawlDate\":\"").append(crawlDate).append("\"}");
        }
        return builder.append(']').toString();
    }

    private static String newsPage(int count, String crawlDate) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append("{\"id\":").append(i + 1)
                    .append(",\"title\":\"t\",\"url\":\"u\",\"description\":\"d\",\"source\":\"reuters.com\",")
                    .append("\"tickers\":[\"AAPL\"],\"tags\":[],\"publishedDate\":\"")
                    .append(crawlDate).append("\",\"crawlDate\":\"").append(crawlDate).append("\"}");
        }
        return builder.append(']').toString();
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
            TiingoTestSupport.MemoryCursorDao cursorDao,
            List<TradeCalendar> calendars,
            TiingoIndexSyncClient sync,
            TiingoRetryPolicy retryPolicy
    ) {
    }
}
