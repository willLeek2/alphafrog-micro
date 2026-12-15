package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.market.persistence.dao.tiingo.TiingoFetchCursorDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.tiingo.TiingoFetchCursor;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

/**
 * 采集游标：{@code daily:{ts_code}}、{@code nav:{ts_code}}、{@code news:crawlDate}、{@code meta:{ts_code}}。
 * 日线/净值游标保存已完成分段的结束日。
 */
@Component
public class TiingoCursorStore {

    private final TiingoFetchCursorDao dao;

    public TiingoCursorStore(TiingoFetchCursorDao dao) {
        this.dao = dao;
    }

    public static String dailyKey(String tsCode) {
        return "daily:" + tsCode;
    }

    public static String navKey(String tsCode) {
        return "nav:" + tsCode;
    }

    public static String metaKey(String tsCode) {
        return "meta:" + tsCode;
    }

    public static String newsKey() {
        return "news:crawlDate";
    }

    public static String newsOffsetKey() {
        return "news:offset";
    }

    public static String newsBatchStartKey() {
        return "news:batchStart";
    }

    public static String newsBatchEndKey() {
        return "news:batchEnd";
    }

    public static String newsBatchMaxCrawlKey() {
        return "news:batchMaxCrawl";
    }

    public static String newsBatchCreatedAtKey() {
        return "news:batchCreatedAt";
    }

    public static String spyCalendarKey() {
        return "calendar:SPY.US";
    }

    public Optional<LocalDate> getDailyDate(String tsCode) {
        return getDate(dailyKey(tsCode));
    }

    public void saveDaily(String tsCode, LocalDate segmentEnd) {
        saveDate(dailyKey(tsCode), segmentEnd);
    }

    public Optional<LocalDate> getNavDate(String tsCode) {
        return getDate(navKey(tsCode));
    }

    public void saveNav(String tsCode, LocalDate segmentEnd) {
        saveDate(navKey(tsCode), segmentEnd);
    }

    public Optional<LocalDate> getMetaDate(String tsCode) {
        return getDate(metaKey(tsCode));
    }

    public void saveMeta(String tsCode, LocalDate completedOn) {
        saveDate(metaKey(tsCode), completedOn);
    }

    public Optional<LocalDate> getSpyCalendarDate() {
        return getDate(spyCalendarKey());
    }

    public void saveSpyCalendar(LocalDate segmentEnd) {
        saveDate(spyCalendarKey(), segmentEnd);
    }

    public Optional<Instant> getNewsCrawlDate() {
        return getValue(newsKey()).map(TiingoCursorStore::parseInstant);
    }

    public void saveNewsCrawlDate(Instant crawlDate) {
        if (crawlDate != null) {
            dao.upsert(newsKey(), crawlDate.toString());
        }
    }

    public Optional<Integer> getNewsOffset() {
        return getValue(newsOffsetKey()).map(raw -> {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        });
    }

    public void saveNewsOffset(int offset) {
        dao.upsert(newsOffsetKey(), Integer.toString(Math.max(0, offset)));
    }

    public Optional<LocalDate> getNewsBatchStart() {
        return getDate(newsBatchStartKey());
    }

    public void saveNewsBatchStart(LocalDate start) {
        if (start != null) {
            saveDate(newsBatchStartKey(), start);
        }
    }

    public Optional<LocalDate> getNewsBatchEnd() {
        return getDate(newsBatchEndKey());
    }

    public void saveNewsBatchEnd(LocalDate end) {
        if (end != null) {
            saveDate(newsBatchEndKey(), end);
        }
    }

    public Optional<Instant> getNewsBatchMaxCrawl() {
        return getValue(newsBatchMaxCrawlKey()).map(TiingoCursorStore::parseInstant);
    }

    public void saveNewsBatchMaxCrawl(Instant crawlDate) {
        if (crawlDate != null) {
            dao.upsert(newsBatchMaxCrawlKey(), crawlDate.toString());
        }
    }

    public Optional<Instant> getNewsBatchCreatedAt() {
        return getValue(newsBatchCreatedAtKey()).map(TiingoCursorStore::parseInstant);
    }

    public void saveNewsBatchCreatedAt(Instant createdAt) {
        if (createdAt != null) {
            dao.upsert(newsBatchCreatedAtKey(), createdAt.toString());
        }
    }

    public void clearNewsPaging() {
        dao.upsert(newsOffsetKey(), "0");
        dao.upsert(newsBatchStartKey(), "");
        dao.upsert(newsBatchEndKey(), "");
        dao.upsert(newsBatchMaxCrawlKey(), "");
        dao.upsert(newsBatchCreatedAtKey(), "");
    }

    public Optional<String> getValue(String key) {
        TiingoFetchCursor row = dao.getByKey(key);
        if (row == null || row.getCursorValue() == null || row.getCursorValue().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(row.getCursorValue());
    }

    private Optional<LocalDate> getDate(String key) {
        return getValue(key).map(MarketDateMillis::parseIsoDate);
    }

    private void saveDate(String key, LocalDate date) {
        if (date != null) {
            dao.upsert(key, date.toString());
        }
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return Instant.parse(raw.trim());
    }
}
