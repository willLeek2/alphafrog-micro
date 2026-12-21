package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import okhttp3.mockwebserver.MockWebServer;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import world.willfrog.alphafrogmicro.market.persistence.dao.tiingo.TiingoFetchCursorDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.tiingo.TiingoFetchCursor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class TiingoTestSupport {

    static final ZoneId NY = ZoneId.of("America/New_York");

    private TiingoTestSupport() {
    }

    static TiingoSettings settings(String token, MockWebServer server) {
        String base = server.url("/").toString().replaceAll("/$", "");
        return new TiingoSettings(
                token,
                "usdcny,eurusd",
                "btcusd,ethusd",
                base,
                server.url("/docs/tiingo/daily/supported_tickers.zip").toString()
        );
    }

    static RestClient restClient(MockWebServer server) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(3));
        return RestClient.builder()
                .baseUrl(server.url("/").toString())
                .requestFactory(factory)
                .requestInterceptor(TiingoClient.requestLoggingInterceptor())
                .build();
    }

    static TiingoRateLimiter limiter(Clock clock) {
        return new TiingoRateLimiter(null, clock, duration -> {
        }, 8000, 85000, TiingoRateLimiter.DAILY_BYTE_CAP, TiingoRateLimiter.MONTHLY_BYTE_CAP);
    }

    static TiingoRateLimiter limiter(Clock clock, int hour, int day) {
        return new TiingoRateLimiter(null, clock, duration -> {
        }, hour, day, TiingoRateLimiter.DAILY_BYTE_CAP, TiingoRateLimiter.MONTHLY_BYTE_CAP);
    }

    static Clock clock(String iso) {
        return Clock.fixed(Instant.parse(iso), NY);
    }

    static MutableClock mutableClock(String iso) {
        return new MutableClock(Instant.parse(iso), NY);
    }

    static final class MutableClock extends Clock {
        private volatile Instant instant;
        private final ZoneId zone;

        MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        void setIso(String iso) {
            this.instant = Instant.parse(iso);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    static byte[] zipCsv(String csv) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(baos)) {
            zip.putNextEntry(new ZipEntry("supported_tickers.csv"));
            zip.write(csv.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return baos.toByteArray();
    }

    static String sampleUniverseCsv() {
        return """
                ticker,exchange,assetType,priceCurrency,startDate,endDate
                AAPL,NASDAQ,Stock,USD,2010-01-01,
                SPY,NYSE ARCA,ETF,USD,2010-01-01,
                BRK.A,NYSE,Stock,USD,2010-01-01,
                VFINX,NMFQS,Mutual Fund,USD,2010-01-01,
                000001,SHG,Stock,CNY,2010-01-01,
                000002,SHE,Stock,CNY,2010-01-01,
                ABCD,PINK,Stock,USD,2010-01-01,
                ZERO,NASDAQ,Stock,USD,2010-01-01,
                OLD,NASDAQ,Stock,USD,1993-01-22,2020-01-01,
                """;
    }

    static String dailyBar(String date, long volume) {
        return """
                [{"date":"%sT00:00:00.000Z","close":10.0,"high":11.0,"low":9.0,"open":10.5,"volume":%d,\
                "adjClose":10.0,"adjHigh":11.0,"adjLow":9.0,"adjOpen":10.5,"adjVolume":%d,"divCash":0.0,"splitFactor":1.0}]
                """.formatted(date, volume, volume);
    }

    static List<LocalDate> nyseOpenDates(LocalDate start, LocalDate end) {
        Set<LocalDate> holidays = nyseHolidays(start.getYear() - 1, end.getYear() + 1);
        List<LocalDate> opens = new ArrayList<>();
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            DayOfWeek week = date.getDayOfWeek();
            if (week == DayOfWeek.SATURDAY || week == DayOfWeek.SUNDAY) {
                continue;
            }
            if (holidays.contains(date)) {
                continue;
            }
            opens.add(date);
        }
        return opens;
    }

    static String spyBarsForDates(List<LocalDate> dates) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < dates.size(); i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append("{\"date\":\"").append(dates.get(i))
                    .append("T00:00:00.000Z\",\"close\":1,\"high\":1,\"low\":1,\"open\":1,\"volume\":1,")
                    .append("\"adjClose\":1,\"adjHigh\":1,\"adjLow\":1,\"adjOpen\":1,\"adjVolume\":1,")
                    .append("\"divCash\":0,\"splitFactor\":1}");
        }
        return builder.append(']').toString();
    }

    static Set<LocalDate> nyseHolidays(int fromYear, int toYear) {
        Set<LocalDate> days = new HashSet<>();
        for (int year = fromYear; year <= toYear; year++) {
            days.add(observedFederal(LocalDate.of(year, 1, 1)));
            days.add(nthWeekdayOfMonth(year, 1, DayOfWeek.MONDAY, 3));
            days.add(nthWeekdayOfMonth(year, 2, DayOfWeek.MONDAY, 3));
            days.add(lastWeekdayOfMonth(year, 5, DayOfWeek.MONDAY));
            days.add(observedFederal(LocalDate.of(year, 7, 4)));
            days.add(nthWeekdayOfMonth(year, 9, DayOfWeek.MONDAY, 1));
            days.add(nthWeekdayOfMonth(year, 11, DayOfWeek.THURSDAY, 4));
            days.add(observedFederal(LocalDate.of(year, 12, 25)));
        }
        return days;
    }

    private static LocalDate observedFederal(LocalDate holiday) {
        if (holiday.getDayOfWeek() == DayOfWeek.SATURDAY) {
            return holiday.minusDays(1);
        }
        if (holiday.getDayOfWeek() == DayOfWeek.SUNDAY) {
            return holiday.plusDays(1);
        }
        return holiday;
    }

    private static LocalDate nthWeekdayOfMonth(int year, int month, DayOfWeek weekday, int n) {
        LocalDate date = LocalDate.of(year, month, 1);
        int seen = 0;
        while (date.getMonthValue() == month) {
            if (date.getDayOfWeek() == weekday) {
                seen++;
                if (seen == n) {
                    return date;
                }
            }
            date = date.plusDays(1);
        }
        throw new IllegalStateException("weekday not found");
    }

    private static LocalDate lastWeekdayOfMonth(int year, int month, DayOfWeek weekday) {
        LocalDate date = LocalDate.of(year, month, 1).plusMonths(1).minusDays(1);
        while (date.getDayOfWeek() != weekday) {
            date = date.minusDays(1);
        }
        return date;
    }

    static String spyBarsCoveringHolidays() {
        return """
                [
                  {"date":"2024-07-03T00:00:00.000Z","close":1,"high":1,"low":1,"open":1,"volume":1,"adjClose":1,"adjHigh":1,"adjLow":1,"adjOpen":1,"adjVolume":1,"divCash":0,"splitFactor":1},
                  {"date":"2024-07-05T00:00:00.000Z","close":1,"high":1,"low":1,"open":1,"volume":1,"adjClose":1,"adjHigh":1,"adjLow":1,"adjOpen":1,"adjVolume":1,"divCash":0,"splitFactor":1},
                  {"date":"2024-11-27T00:00:00.000Z","close":1,"high":1,"low":1,"open":1,"volume":1,"adjClose":1,"adjHigh":1,"adjLow":1,"adjOpen":1,"adjVolume":1,"divCash":0,"splitFactor":1},
                  {"date":"2024-11-29T00:00:00.000Z","close":1,"high":1,"low":1,"open":1,"volume":1,"adjClose":1,"adjHigh":1,"adjLow":1,"adjOpen":1,"adjVolume":1,"divCash":0,"splitFactor":1},
                  {"date":"2024-12-24T00:00:00.000Z","close":1,"high":1,"low":1,"open":1,"volume":1,"adjClose":1,"adjHigh":1,"adjLow":1,"adjOpen":1,"adjVolume":1,"divCash":0,"splitFactor":1},
                  {"date":"2024-12-26T00:00:00.000Z","close":1,"high":1,"low":1,"open":1,"volume":1,"adjClose":1,"adjHigh":1,"adjLow":1,"adjOpen":1,"adjVolume":1,"divCash":0,"splitFactor":1}
                ]
                """;
    }

    static final class MemoryCursorDao implements TiingoFetchCursorDao {
        private final Map<String, String> store = new ConcurrentHashMap<>();

        @Override
        public TiingoFetchCursor getByKey(String cursorKey) {
            String value = store.get(cursorKey);
            if (value == null) {
                return null;
            }
            TiingoFetchCursor cursor = new TiingoFetchCursor();
            cursor.setCursorKey(cursorKey);
            cursor.setCursorValue(value);
            return cursor;
        }

        @Override
        public int upsert(String cursorKey, String cursorValue) {
            store.put(cursorKey, cursorValue);
            return 1;
        }

        Map<String, String> snapshot() {
            return store;
        }
    }
}
