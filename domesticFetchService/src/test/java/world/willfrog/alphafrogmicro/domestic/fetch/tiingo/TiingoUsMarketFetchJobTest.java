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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
            fx.cursorDao.upsert("daily:AAPL.US", "2015-06-30");

            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2019, 12, 31), "AAPL.US"));

            List<String> urls = takeUrls(server);
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/AAPL/prices")
                    && u.contains("startDate=2015-07-01")));
            assertFalse(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/AAPL/prices")
                    && u.contains("startDate=2010-01-01")
                    && u.contains("endDate=2014-12-31")));
            assertTrue(urls.stream().noneMatch(u -> u.contains("/tiingo/daily/AAPL/prices")
                    && (u.contains("startDate=2015-06-30") || u.contains("startDate=2010-01-01"))));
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
    void laggedZipEndDateStillActiveAndFetched() throws Exception {
        String csv = """
                ticker,exchange,assetType,priceCurrency,startDate,endDate
                SPY,NYSE,ETF,USD,1993-01-29,2024-07-02
                """;
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getRequestUrl().encodedPath();
                    if (path.contains("supported_tickers")) {
                        Buffer body = new Buffer();
                        body.write(TiingoTestSupport.zipCsv(csv));
                        return new MockResponse().setResponseCode(200).setBody(body);
                    }
                    if (path.contains("/tiingo/daily/SPY/prices")) {
                        return json(TiingoTestSupport.dailyBar("2024-07-02", 100));
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(LocalDate.of(2024, 7, 2), LocalDate.of(2024, 7, 2), null));
            UsStockInfo spy = fx.stockInfos.stream()
                    .filter(s -> "SPY.US".equals(s.getTsCode()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(Boolean.TRUE, spy.getIsActive());
            assertTrue(fx.stockDailies.stream().anyMatch(d -> "SPY.US".equals(d.getTsCode())));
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
            List<LocalDate> opens = TiingoTestSupport.nyseOpenDates(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31));
            server.setDispatcher(spyCalendarDispatcher(json(TiingoTestSupport.spyBarsForDates(opens)), json("[]")));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31), "SPY.US"));
            assertFalse(fx.calendars.isEmpty());
            assertEquals("2014-12-31", fx.cursorDao.snapshot().get("calendar:SPY.US"));
            long nyseOpen = fx.calendars.stream()
                    .filter(row -> "NYSE".equals(row.getExchange()) && row.getIsOpen() == 1)
                    .count();
            assertEquals(opens.size(), nyseOpen);
            assertEquals(LocalDate.of(2010, 1, 4), opens.get(0));
            assertEquals(LocalDate.of(2014, 12, 31), opens.get(opens.size() - 1));
            long july4 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 7, 4));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == july4 && row.getIsOpen() == 0));
            long xmas = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 25));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == xmas && row.getIsOpen() == 0));
        }
    }

    @Test
    void spyCalendarTodayUnpublishedDoesNotWriteTodayClosed() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(spyCalendarDispatcher(json(spyBarsAt("2024-07-02")), json(spyBarsAt("2024-07-02"))));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.cursorDao.upsert("calendar:SPY.US", "2024-07-01");
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2024, 7, 2), LocalDate.of(2024, 7, 3), "SPY.US"));
            long yesterdayTs = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2024, 7, 2));
            long todayTs = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2024, 7, 3));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == yesterdayTs && row.getIsOpen() == 1));
            assertTrue(fx.calendars.stream().noneMatch(row ->
                    row.getCalDateTimestamp() == todayTs));
            assertEquals("2024-07-02", fx.cursorDao.snapshot().get("calendar:SPY.US"));
        }
    }

    @Test
    void spyCalendarWriteEndStopsAtLastConfirmedOpenWhenTailWeekdaysMissing() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            List<LocalDate> opens = new ArrayList<>(TiingoTestSupport.nyseOpenDates(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 29)));
            server.setDispatcher(spyCalendarDispatcher(json(TiingoTestSupport.spyBarsForDates(opens)), json("[]")));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31), "SPY.US"));
            long dec29 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 29));
            long dec30 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 30));
            long dec31 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 31));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == dec29 && row.getIsOpen() == 1));
            assertTrue(fx.calendars.stream().noneMatch(row -> row.getCalDateTimestamp() == dec30));
            assertTrue(fx.calendars.stream().noneMatch(row -> row.getCalDateTimestamp() == dec31));
            assertEquals("2014-12-29", fx.cursorDao.snapshot().get("calendar:SPY.US"));
        }
    }

    @Test
    void spyCalendarTruncatedFirstSegmentDoesNotSkipIntoNextSegment() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            List<LocalDate> firstOpens = new ArrayList<>(TiingoTestSupport.nyseOpenDates(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 29)));
            List<LocalDate> remainder = TiingoTestSupport.nyseOpenDates(
                    LocalDate.of(2014, 12, 30), LocalDate.of(2015, 1, 2));
            server.setDispatcher(spyCalendarDispatcher(
                    json(TiingoTestSupport.spyBarsForDates(firstOpens)),
                    json(TiingoTestSupport.spyBarsForDates(remainder))));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2015, 1, 2), "SPY.US"));
            long dec29 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 29));
            long dec30 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 30));
            long dec31 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 31));
            long jan2 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2015, 1, 2));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == dec29 && row.getIsOpen() == 1));
            assertTrue(fx.calendars.stream().noneMatch(row -> row.getCalDateTimestamp() == dec30));
            assertTrue(fx.calendars.stream().noneMatch(row -> row.getCalDateTimestamp() == dec31));
            assertTrue(fx.calendars.stream().noneMatch(row -> row.getCalDateTimestamp() == jan2));
            assertEquals("2014-12-29", fx.cursorDao.snapshot().get("calendar:SPY.US"));

            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2015, 1, 2), "SPY.US"));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == dec30 && row.getIsOpen() == 1));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == dec31 && row.getIsOpen() == 1));
            TradeCalendar jan2Nyse = fx.calendars.stream()
                    .filter(row -> "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == jan2)
                    .findFirst()
                    .orElseThrow();
            assertEquals(1, jan2Nyse.getIsOpen());
            assertEquals(dec31, jan2Nyse.getPreTradeDateTimestamp());
            assertEquals("2015-01-02", fx.cursorDao.snapshot().get("calendar:SPY.US"));
        }
    }

    @Test
    void spyCalendarHolidaySegmentEndLeavesClosedDaysForNextRun() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            List<LocalDate> firstOpens = TiingoTestSupport.nyseOpenDates(
                    LocalDate.of(2011, 7, 5), LocalDate.of(2016, 7, 4));
            List<LocalDate> remainder = TiingoTestSupport.nyseOpenDates(
                    LocalDate.of(2016, 7, 2), LocalDate.of(2020, 1, 1));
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
                    if (path.contains("/tiingo/daily/SPY/prices") && full.contains("startDate=2011-07-05")) {
                        return json(TiingoTestSupport.spyBarsForDates(firstOpens));
                    }
                    if (path.contains("/tiingo/daily/SPY/prices") && full.contains("startDate=2016-07-02")) {
                        return json(TiingoTestSupport.spyBarsForDates(remainder));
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
                    LocalDate.of(2011, 7, 5), LocalDate.of(2020, 1, 1), "SPY.US"));
            long jul1 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2016, 7, 1));
            long jul2 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2016, 7, 2));
            long jul3 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2016, 7, 3));
            long jul4 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2016, 7, 4));
            long jul5 = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2016, 7, 5));
            assertEquals("2016-07-01", fx.cursorDao.snapshot().get("calendar:SPY.US"));
            assertTrue(fx.calendars.stream().noneMatch(row -> row.getCalDateTimestamp() == jul2));
            assertTrue(fx.calendars.stream().noneMatch(row -> row.getCalDateTimestamp() == jul3));
            assertTrue(fx.calendars.stream().noneMatch(row -> row.getCalDateTimestamp() == jul4));

            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2011, 7, 5), LocalDate.of(2020, 1, 1), "SPY.US"));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == jul2 && row.getIsOpen() == 0));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == jul3 && row.getIsOpen() == 0));
            assertTrue(fx.calendars.stream().anyMatch(row ->
                    "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == jul4 && row.getIsOpen() == 0));
            TradeCalendar jul5Nyse = fx.calendars.stream()
                    .filter(row -> "NYSE".equals(row.getExchange()) && row.getCalDateTimestamp() == jul5)
                    .findFirst()
                    .orElseThrow();
            assertEquals(1, jul5Nyse.getIsOpen());
            assertEquals(jul1, jul5Nyse.getPreTradeDateTimestamp());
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
                        return json(TiingoTestSupport.spyBarsForDates(TiingoTestSupport.nyseOpenDates(
                                LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31))));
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
    void newsPagingKeepsFrozenPublishedDateWindowAndCapturesEveryId() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            NewsCatalog catalog = NewsCatalog.spanningThreeDays(11_000);
            server.setDispatcher(newsCatalogDispatcher(catalog));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());

            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("15000", fx.cursorDao.snapshot().get("news:offset"));
            assertEquals("2024-07-04", fx.cursorDao.snapshot().get("news:batchEnd"));
            assertEquals("2010-01-01", fx.cursorDao.snapshot().get("news:batchStart"));
            String crawlAfterFirst = fx.cursorDao.snapshot().get("news:crawlDate");
            assertTrue(crawlAfterFirst == null || crawlAfterFirst.isBlank());

            catalog.add(40_001L, Instant.parse("2024-06-02T08:00:00Z"), Instant.parse("2024-06-01T00:00:30Z"));
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("30000", fx.cursorDao.snapshot().get("news:offset"));
            assertEquals("2024-07-04", fx.cursorDao.snapshot().get("news:batchEnd"));

            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("0", fx.cursorDao.snapshot().get("news:offset"));
            assertTrue(fx.cursorDao.snapshot().get("news:crawlDate") != null
                    && !fx.cursorDao.snapshot().get("news:crawlDate").isBlank());

            catalog.add(50_001L, Instant.parse("2024-07-04T10:00:00Z"), Instant.parse("2024-07-04T12:00:00Z"));
            catalog.add(50_002L, Instant.parse("2024-01-15T09:00:00Z"), Instant.parse("2024-07-04T12:00:01Z"));
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("0", fx.cursorDao.snapshot().get("news:offset"));

            Set<Long> ids = new HashSet<>();
            for (UsMarketNews row : fx.news) {
                ids.add(row.getTiingoId());
            }
            for (long id = 1; id <= 33_000; id++) {
                assertTrue(ids.contains(id), "missing tiingo_id " + id);
            }
            assertTrue(ids.contains(40_001L));
            assertTrue(ids.contains(50_001L));
            assertTrue(ids.contains(50_002L));

            List<String> urls = takeUrls(server);
            List<String> newsUrls = urls.stream().filter(u -> u.contains("/tiingo/news")).toList();
            assertTrue(newsUrls.stream().allMatch(u -> u.contains("startDate=2010-01-01")));
            assertTrue(newsUrls.stream().anyMatch(u -> u.contains("offset=15000") && u.contains("endDate=2024-07-04")));
            assertTrue(newsUrls.stream().noneMatch(u -> u.contains("startDate=2024-07-04") && u.contains("offset=15000")));
            assertTrue(newsUrls.size() <= 40, "incremental should stop at watermark, news calls=" + newsUrls.size());
        }
    }

    @Test
    void newsEmptyFirstPageDoesNotWriteCrawlWatermarkSoLaterBackfillCanStart() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            NewsCatalog catalog = new NewsCatalog();
            server.setDispatcher(newsCatalogDispatcher(catalog));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());

            fx.job.runWindow2(TiingoFetchParams.scheduled());
            String crawlDate = fx.cursorDao.snapshot().get("news:crawlDate");
            assertTrue(crawlDate == null || crawlDate.isBlank());
            assertTrue(fx.news.isEmpty());

            catalog.add(1L, Instant.parse("2024-06-01T12:00:00Z"), Instant.parse("2024-06-01T12:00:01Z"));
            catalog.add(2L, Instant.parse("2024-06-02T12:00:00Z"), Instant.parse("2024-06-02T12:00:01Z"));
            catalog.add(3L, Instant.parse("2024-06-03T12:00:00Z"), Instant.parse("2024-06-03T12:00:01Z"));
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            Set<Long> ids = new HashSet<>();
            for (UsMarketNews row : fx.news) {
                ids.add(row.getTiingoId());
            }
            assertTrue(ids.contains(1L));
            assertTrue(ids.contains(2L));
            assertTrue(ids.contains(3L));
        }
    }

    @Test
    void newsFirstPageFailureRefreshesStaleBatchEndAndIngestsLaterPublishedNews() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            NewsCatalog catalog = new NewsCatalog();
            catalog.add(90_001L, Instant.parse("2024-07-04T12:00:00Z"), Instant.parse("2024-07-05T04:00:00Z"));
            for (int i = 0; i < 1100; i++) {
                catalog.add(80_000L + i,
                        Instant.parse("2024-07-05T00:30:00Z"),
                        Instant.parse("2024-07-05T03:59:00Z").minusSeconds(i));
            }
            catalog.add(90_002L, Instant.parse("2024-07-05T01:00:00Z"), Instant.parse("2024-07-05T01:05:00Z"));
            java.util.concurrent.atomic.AtomicBoolean failNews = new java.util.concurrent.atomic.AtomicBoolean(true);
            server.setDispatcher(failingThenCatalogDispatcher(catalog, failNews));
            server.start();
            TiingoTestSupport.MutableClock clock = TiingoTestSupport.mutableClock("2024-07-04T01:20:00-04:00");
            Fixture fx = fixture(server, "token", clock);
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());
            fx.cursorDao.upsert("news:batchEnd", "2024-07-04");
            fx.cursorDao.upsert("news:offset", "0");

            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertTrue(fx.news.stream().noneMatch(row -> Long.valueOf(90_002L).equals(row.getTiingoId())));

            failNews.set(false);
            clock.setIso("2024-07-05T01:20:00-04:00");
            fx.job.runWindow2(TiingoFetchParams.scheduled());

            Set<Long> ids = new HashSet<>();
            for (UsMarketNews row : fx.news) {
                ids.add(row.getTiingoId());
            }
            assertTrue(ids.contains(90_002L), "new article published after stale endDate must be ingested");
            assertTrue(ids.contains(90_001L));
            List<String> newsUrls = takeUrls(server).stream().filter(u -> u.contains("/tiingo/news")).toList();
            assertTrue(newsUrls.stream().anyMatch(u -> u.contains("endDate=2024-07-05")));
        }
    }

    @Test
    void newsPagingResumesAcrossUtcMidnightAndIngestsNewsExcludedByFrozenEndDate() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            NewsCatalog catalog = NewsCatalog.spanningThreeDays(11_000);
            server.setDispatcher(newsCatalogDispatcher(catalog));
            server.start();
            TiingoTestSupport.MutableClock clock = TiingoTestSupport.mutableClock("2024-07-04T01:20:00-04:00");
            Fixture fx = fixture(server, "token", clock);
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());

            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("15000", fx.cursorDao.snapshot().get("news:offset"));
            assertEquals("2024-07-04", fx.cursorDao.snapshot().get("news:batchEnd"));
            String createdAt = fx.cursorDao.snapshot().get("news:batchCreatedAt");
            assertTrue(createdAt != null && !createdAt.isBlank());

            clock.setIso("2024-07-05T01:20:00-04:00");
            catalog.add(40_001L, Instant.parse("2024-07-04T12:00:00Z"), Instant.parse("2024-07-05T04:00:00Z"));
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("30000", fx.cursorDao.snapshot().get("news:offset"));
            assertEquals("2024-07-04", fx.cursorDao.snapshot().get("news:batchEnd"));

            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertEquals("0", fx.cursorDao.snapshot().get("news:offset"));
            Instant watermark = Instant.parse(fx.cursorDao.snapshot().get("news:crawlDate"));
            assertFalse(watermark.isAfter(Instant.parse(createdAt)),
                    "global crawlDate must not pass the batch creation instant");

            catalog.add(50_002L, Instant.parse("2024-07-05T01:00:00Z"), Instant.parse("2024-07-05T01:05:00Z"));
            for (int i = 0; i < 1100; i++) {
                catalog.add(60_000L + i,
                        Instant.parse("2024-07-05T00:30:00Z"),
                        Instant.parse("2024-07-05T03:59:00Z").minusSeconds(i));
            }
            fx.job.runWindow2(TiingoFetchParams.scheduled());

            Set<Long> ids = new HashSet<>();
            for (UsMarketNews row : fx.news) {
                ids.add(row.getTiingoId());
            }
            for (long id = 1; id <= 33_000; id++) {
                assertTrue(ids.contains(id), "missing tiingo_id " + id);
            }
            assertTrue(ids.contains(40_001L));
            assertTrue(ids.contains(50_002L), "article excluded by frozen endDate must be ingested next batch");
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
            assertEquals("2019-12-31", cursorAfterDay1);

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
    void historicalPartialPriceResponseDoesNotSkipUnseenDates() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            java.util.concurrent.atomic.AtomicInteger nextStart2014July = new java.util.concurrent.atomic.AtomicInteger();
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
                        return json(TiingoTestSupport.dailyBar("2014-06-30", 100));
                    }
                    if (path.contains("/tiingo/daily/AAPL/prices") && full.contains("startDate=2014-07-01")) {
                        nextStart2014July.incrementAndGet();
                        return json(TiingoTestSupport.dailyBar("2014-07-01", 100));
                    }
                    if (path.contains("/tiingo/daily/SPY/prices")) {
                        return json(TiingoTestSupport.spyBarsForDates(TiingoTestSupport.nyseOpenDates(
                                LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31))));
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
            day1.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31), "AAPL.US"));
            assertEquals("2014-06-30", day1.cursorDao.snapshot().get("daily:AAPL.US"));

            Fixture day2 = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T20:20:00-04:00"));
            day2.cursorDao.upsert("daily:AAPL.US", "2014-06-30");
            when(day2.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(day2.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            day2.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31), "AAPL.US"));
            assertTrue(nextStart2014July.get() >= 1);
        }
    }

    @Test
    void todayPartialPriceResponseDoesNotSkipUnconfirmedTail() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            java.util.concurrent.atomic.AtomicInteger july2Requests = new java.util.concurrent.atomic.AtomicInteger();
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
                    if (path.contains("/tiingo/daily/AAPL/prices") && full.contains("startDate=2024-01-01")) {
                        return json(TiingoTestSupport.dailyBar("2024-07-01", 100));
                    }
                    if (path.contains("/tiingo/daily/AAPL/prices") && full.contains("startDate=2024-07-02")) {
                        july2Requests.incrementAndGet();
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
            day1.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2024, 1, 1), LocalDate.of(2024, 7, 3), "AAPL.US"));
            assertEquals("2024-07-01", day1.cursorDao.snapshot().get("daily:AAPL.US"));

            Fixture day2 = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            day2.cursorDao.upsert("daily:AAPL.US", "2024-07-01");
            when(day2.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(day2.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            day2.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2024, 1, 1), LocalDate.of(2024, 7, 3), "AAPL.US"));
            assertTrue(july2Requests.get() >= 1);
            assertEquals("2024-07-01", day2.cursorDao.snapshot().get("daily:AAPL.US"));
        }
    }

    @Test
    void emptyOrNotFoundTailThatTouchesTodayDoesNotAdvance() throws Exception {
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
                    if (path.contains("/tiingo/daily/AAPL/prices") && full.contains("startDate=2024-07-02")) {
                        return new MockResponse().setResponseCode(404).setBody("[]");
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
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.cursorDao.upsert("daily:AAPL.US", "2024-07-01");
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2024, 7, 2), LocalDate.of(2024, 7, 3), "AAPL.US"));
            assertEquals("2024-07-01", fx.cursorDao.snapshot().get("daily:AAPL.US"));
            fx.job.runWindow1(new TiingoFetchParams(
                    LocalDate.of(2024, 7, 2), LocalDate.of(2024, 7, 3), "AAPL.US"));
            List<String> urls = takeUrls(server);
            long july2 = urls.stream().filter(u -> u.contains("/tiingo/daily/AAPL/prices")
                    && u.contains("startDate=2024-07-02")).count();
            assertTrue(july2 >= 2);
        }
    }

    @Test
    void fundWindowTwoDoesNotSkipUnpublishedNewYorkYesterday() throws Exception {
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
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            assertFalse("2024-07-03".equals(fx.cursorDao.snapshot().get("nav:VFINX.US")));
            fx.job.runWindow2(TiingoFetchParams.scheduled());
            List<String> urls = takeUrls(server);
            long yesterday = urls.stream().filter(u -> u.contains("/tiingo/daily/VFINX/prices")
                    && u.contains("endDate=2024-07-03")).count();
            assertTrue(yesterday >= 2);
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


    @Test
    void legacyZipStartAndCursorNeverRequestBefore2010ForWindow1() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            String csv = """
                    ticker,exchange,assetType,priceCurrency,startDate,endDate
                    AAPL,NASDAQ,Stock,USD,1980-01-02,
                    VFINX,NMFQS,Mutual Fund,USD,1980-01-02,
                    """;
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getRequestUrl().encodedPath();
                    if (path.contains("supported_tickers")) {
                        Buffer body = new Buffer();
                        body.write(TiingoTestSupport.zipCsv(csv));
                        return new MockResponse().setResponseCode(200).setBody(body);
                    }
                    if (path.contains("/tiingo/daily/")) {
                        return json("[]");
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-03T20:20:00-04:00"));
            when(fx.stockInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            when(fx.fundInfoDao.listActiveMissingName(anyInt())).thenReturn(List.of());
            fx.cursorDao.upsert("daily:AAPL.US", "2005-12-31");

            fx.job.runWindow1(TiingoFetchParams.scheduled());

            List<String> urls = takeUrls(server);
            List<String> priceUrls = urls.stream()
                    .filter(u -> u.contains("/tiingo/daily/") && u.contains("/prices"))
                    .toList();
            assertFalse(priceUrls.isEmpty());
            for (String url : priceUrls) {
                LocalDate start = queryDate(url, "startDate");
                assertTrue(start != null && !start.isBefore(LocalDate.of(2010, 1, 1)),
                        "price request starts before 2010: " + url);
            }
            assertTrue(priceUrls.stream().anyMatch(u -> u.contains("/tiingo/daily/AAPL/prices")
                    && u.contains("startDate=2010-01-01")));
            assertTrue(priceUrls.stream().anyMatch(u -> u.contains("/tiingo/daily/SPY/prices")
                    && u.contains("startDate=2010-01-01")));
        }
    }

    @Test
    void legacyFundStartAndCursorNeverRequestBefore2010ForWindow2() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(window2FloorDispatcher());
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            UsFundInfo fund = new UsFundInfo();
            fund.setTsCode("VFINX.US");
            fund.setTicker("VFINX");
            fund.setIsActive(true);
            fund.setStartDate(LocalDate.of(1980, 1, 2));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenAnswer(inv ->
                    ((Integer) inv.getArgument(0)) == 0 ? List.of(fund) : List.of());
            fx.cursorDao.upsert("nav:VFINX.US", "2005-12-31");

            fx.job.runWindow2(TiingoFetchParams.scheduled());

            List<String> urls = takeUrls(server);
            assertAllDatedRequestsStartAtOrAfter2010(urls);
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/daily/VFINX/prices")
                    && u.contains("startDate=2010-01-01")));
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/fx/usdcny/prices")
                    && u.contains("startDate=2010-01-01")));
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/crypto/prices")
                    && u.contains("startDate=2010-01-01")));
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/news")
                    && u.contains("startDate=2010-01-01")));
        }
    }

    @Test
    void manualStartDateBefore2010IsClampedForWindow2() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(window2FloorDispatcher());
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());

            fx.job.runWindow2(new TiingoFetchParams(
                    LocalDate.of(2000, 1, 1), LocalDate.of(2010, 1, 10), null));

            List<String> urls = takeUrls(server);
            assertAllDatedRequestsStartAtOrAfter2010(urls);
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/fx/usdcny/prices")
                    && u.contains("startDate=2010-01-01") && u.contains("endDate=2010-01-10")));
            assertTrue(urls.stream().anyMatch(u -> u.contains("/tiingo/crypto/prices")
                    && u.contains("startDate=2010-01-01") && u.contains("endDate=2010-01-10")));
        }
    }

    @Test
    void manualCorporateActionsClampsPre2010StartDate() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(window2FloorDispatcher());
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());

            fx.job.runWindow2(new TiingoFetchParams(
                    LocalDate.of(2000, 1, 1), LocalDate.of(2024, 12, 31), "AAPL.US"));
            fx.job.runWindow2(new TiingoFetchParams(
                    LocalDate.of(2000, 1, 1), LocalDate.of(2005, 1, 1), "AAPL.US"));

            List<String> urls = takeUrls(server);
            List<String> corporateUrls = urls.stream()
                    .filter(u -> u.contains("/tiingo/corporate-actions/AAPL/"))
                    .toList();
            assertEquals(2, corporateUrls.size(),
                    "request range entirely before 2010 must not call ticker corporate actions");
            for (String url : corporateUrls) {
                assertTrue(url.contains("startExDate=2010-01-01"), "corporate action starts before 2010: " + url);
                assertTrue(url.contains("endExDate=2024-12-31"));
            }
        }
    }

    @Test
    void newsLegacyInProgressBatchWithoutStartDateRestartsFromZero() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            NewsCatalog catalog = NewsCatalog.spanningThreeDays(11_000);
            server.setDispatcher(newsCatalogDispatcher(catalog));
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());
            fx.cursorDao.upsert("news:offset", "15000");
            fx.cursorDao.upsert("news:batchEnd", "2024-07-04");
            fx.cursorDao.upsert("news:batchCreatedAt", "2024-07-04T05:00:00Z");
            fx.cursorDao.upsert("news:batchMaxCrawl", "2024-06-03T00:00:00Z");

            fx.job.runWindow2(TiingoFetchParams.scheduled());

            List<String> newsUrls = takeUrls(server).stream()
                    .filter(u -> u.contains("/tiingo/news"))
                    .toList();
            assertFalse(newsUrls.isEmpty());
            assertTrue(newsUrls.stream().allMatch(u -> u.contains("startDate=2010-01-01")),
                    "restarted news batch must carry the 2010 floor");
            assertTrue(newsUrls.stream().anyMatch(u -> u.contains("offset=0")),
                    "legacy in-progress batch must restart from offset 0");
            assertTrue(newsUrls.stream().noneMatch(u -> u.contains("offset=15000") && !u.contains("startDate=")));
            assertEquals("15000", fx.cursorDao.snapshot().get("news:offset"));
            assertEquals("2010-01-01", fx.cursorDao.snapshot().get("news:batchStart"));
            assertEquals(15_000, fx.news.size());
            assertTrue(fx.news.stream().allMatch(row -> row.getPublishedDate() != null
                    && !row.getPublishedDate().isBefore(Instant.parse("2010-01-01T00:00:00Z"))));
        }
    }

    @Test
    void newsDropsPublishedDateBefore2010EvenIfUpstreamReturnsIt() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getRequestUrl().encodedPath();
                    if (path.equals("/tiingo/news")) {
                        return json("""
                                [{"id":901,"title":"old","url":"u","description":"d","source":"reuters.com",
                                  "tickers":["AAPL"],"tags":[],
                                  "publishedDate":"2009-12-31T23:00:00.000Z","crawlDate":"2009-12-31T23:05:00.000Z"},
                                 {"id":902,"title":"new","url":"u","description":"d","source":"reuters.com",
                                  "tickers":["AAPL"],"tags":[],
                                  "publishedDate":"2024-06-01T12:00:00.000Z","crawlDate":"2024-06-01T12:05:00.000Z"}]
                                """);
                    }
                    if (path.contains("/tiingo/fx/") || path.contains("/tiingo/crypto/prices")
                            || path.contains("/tiingo/daily/") || path.contains("/tiingo/corporate-actions/")) {
                        return json("[]");
                    }
                    return new MockResponse().setResponseCode(404).setBody("missing");
                }
            });
            server.start();
            Fixture fx = fixture(server, "token", TiingoTestSupport.clock("2024-07-04T01:20:00-04:00"));
            when(fx.fundInfoDao.getAll(anyInt(), anyInt())).thenReturn(List.of());

            fx.job.runWindow2(TiingoFetchParams.scheduled());

            assertEquals(1, fx.news.size());
            assertEquals(902L, fx.news.get(0).getTiingoId());
            List<String> newsUrls = takeUrls(server).stream()
                    .filter(u -> u.contains("/tiingo/news"))
                    .toList();
            assertTrue(newsUrls.stream().allMatch(u -> u.contains("startDate=2010-01-01")));
        }
    }

    private static Dispatcher window2FloorDispatcher() {
        return new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getRequestUrl().encodedPath();
                String full = request.getRequestUrl().toString();
                if (path.equals("/tiingo/news")) {
                    return json("[]");
                }
                if (path.contains("/tiingo/fx/usdcny/prices") && full.contains("2020-01-02")) {
                    return json("[]");
                }
                if (path.contains("/tiingo/corporate-actions/splits") && full.contains("2020-08-31")) {
                    return json("[]");
                }
                if (path.contains("/tiingo/corporate-actions/") || path.contains("/tiingo/crypto/prices")
                        || path.contains("/tiingo/daily/") || path.contains("/tiingo/fx/")) {
                    return json("[]");
                }
                return new MockResponse().setResponseCode(404).setBody("missing");
            }
        };
    }

    private static void assertAllDatedRequestsStartAtOrAfter2010(List<String> urls) {
        List<String> dated = urls.stream()
                .filter(u -> u.contains("/tiingo/daily/") || u.contains("/tiingo/fx/")
                        || u.contains("/tiingo/crypto/prices") || u.contains("/tiingo/news"))
                .toList();
        assertFalse(dated.isEmpty());
        for (String url : dated) {
            LocalDate start = queryDate(url, "startDate");
            assertTrue(start != null && !start.isBefore(LocalDate.of(2010, 1, 1)),
                    "request starts before or without 2010 startDate: " + url);
        }
    }

    private static LocalDate queryDate(String url, String name) {
        String token = name + "=";
        int idx = url.indexOf(token);
        if (idx < 0) {
            return null;
        }
        String rest = url.substring(idx + token.length());
        int amp = rest.indexOf('&');
        if (amp >= 0) {
            rest = rest.substring(0, amp);
        }
        return LocalDate.parse(rest);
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

    private static Dispatcher newsCatalogDispatcher(NewsCatalog catalog) {
        return failingThenCatalogDispatcher(catalog, null);
    }

    private static Dispatcher failingThenCatalogDispatcher(NewsCatalog catalog,
                                                           java.util.concurrent.atomic.AtomicBoolean failNews) {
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
                if (path.equals("/tiingo/news")) {
                    if (failNews != null && failNews.get()) {
                        return new MockResponse().setResponseCode(500).setBody("unavailable");
                    }
                    LocalDate start = parseQueryDate(request, "startDate");
                    LocalDate end = parseQueryDate(request, "endDate");
                    int offset = parseQueryInt(request, "offset");
                    int limit = parseQueryInt(request, "limit");
                    return json(catalog.page(start, end, offset, limit));
                }
                if (path.contains("/tiingo/fx/usdcny/prices") && full.contains("2020-01-02")) {
                    return new MockResponse().setResponseCode(403).setBody("[]");
                }
                if (path.contains("/tiingo/corporate-actions/splits") && full.contains("2020-08-31")) {
                    return new MockResponse().setResponseCode(404).setBody("[]");
                }
                if (path.contains("/tiingo/fx/") || path.contains("/tiingo/crypto/prices")
                        || path.contains("/tiingo/daily/") || path.contains("/tiingo/corporate-actions/")) {
                    return json("[]");
                }
                return new MockResponse().setResponseCode(404).setBody("missing");
            }
        };
    }

    private static LocalDate parseQueryDate(RecordedRequest request, String name) {
        String raw = request.getRequestUrl().queryParameter(name);
        return raw == null || raw.isBlank() ? null : LocalDate.parse(raw);
    }

    private static int parseQueryInt(RecordedRequest request, String name) {
        String raw = request.getRequestUrl().queryParameter(name);
        return raw == null || raw.isBlank() ? 0 : Integer.parseInt(raw);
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

    private static final class NewsCatalog {
        private final List<Article> articles = new CopyOnWriteArrayList<>();

        private record Article(long id, Instant published, Instant crawl) {
        }

        static NewsCatalog spanningThreeDays(int perDay) {
            NewsCatalog catalog = new NewsCatalog();
            Instant crawlBase = Instant.parse("2024-06-01T00:00:00Z");
            Instant[] published = new Instant[]{
                    Instant.parse("2024-06-01T12:00:00Z"),
                    Instant.parse("2024-06-02T12:00:00Z"),
                    Instant.parse("2024-06-03T12:00:00Z")
            };
            long id = 1;
            for (int day = 0; day < 3; day++) {
                for (int i = 0; i < perDay; i++) {
                    catalog.articles.add(new Article(id, published[day], crawlBase.plusSeconds(id)));
                    id++;
                }
            }
            return catalog;
        }

        void add(long id, Instant published, Instant crawl) {
            articles.add(new Article(id, published, crawl));
        }

        String page(LocalDate startDate, LocalDate endDate, int offset, int limit) {
            List<Article> filtered = new ArrayList<>();
            for (Article article : articles) {
                LocalDate published = article.published.atZone(ZoneOffset.UTC).toLocalDate();
                if (startDate != null && published.isBefore(startDate)) {
                    continue;
                }
                if (endDate != null && published.isAfter(endDate)) {
                    continue;
                }
                filtered.add(article);
            }
            filtered.sort(Comparator.comparing(Article::crawl).reversed());
            int from = Math.max(0, Math.min(offset, filtered.size()));
            int to = Math.max(from, Math.min(offset + limit, filtered.size()));
            StringBuilder builder = new StringBuilder("[");
            for (int i = from; i < to; i++) {
                if (i > from) {
                    builder.append(',');
                }
                Article article = filtered.get(i);
                builder.append("{\"id\":").append(article.id)
                        .append(",\"title\":\"t\",\"url\":\"u\",\"description\":\"d\",\"source\":\"reuters.com\",")
                        .append("\"tickers\":[\"AAPL\"],\"tags\":[],\"publishedDate\":\"")
                        .append(article.published).append("\",\"crawlDate\":\"").append(article.crawl).append("\"}");
            }
            return builder.append(']').toString();
        }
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
