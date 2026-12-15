package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import world.willfrog.alphafrogmicro.market.persistence.pojo.rag.UsMarketNews;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 新闻入库：tickers/tags 转大写并保留连字符；{@code BRK.A} 写成 {@code BRK-A}。
 */
public final class TiingoNewsMapper {

    private TiingoNewsMapper() {
    }

    public record Page(List<UsMarketNews> rows, int rawCount, int skipped) {
    }

    public static List<UsMarketNews> parse(String json) {
        return parsePage(json).rows();
    }

    public static Page parsePage(String json) {
        List<UsMarketNews> rows = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return new Page(rows, 0, 0);
        }
        Object parsed = JSON.parse(json);
        if (!(parsed instanceof JSONArray array)) {
            return new Page(rows, 0, 0);
        }
        int skipped = 0;
        for (int i = 0; i < array.size(); i++) {
            try {
                JSONObject obj = array.getJSONObject(i);
                if (obj == null) {
                    skipped++;
                    continue;
                }
                Long id = obj.getLong("id");
                if (id == null) {
                    skipped++;
                    continue;
                }
                UsMarketNews news = new UsMarketNews();
                news.setTiingoId(id);
                news.setTitle(obj.getString("title"));
                news.setUrl(obj.getString("url"));
                news.setDescription(obj.getString("description"));
                news.setSource(obj.getString("source"));
                news.setTickersJson(JSON.toJSONString(uppercaseTickers(obj.getJSONArray("tickers"))));
                news.setTagsJson(JSON.toJSONString(uppercaseTags(obj.getJSONArray("tags"))));
                news.setPublishedDate(parseInstant(obj.getString("publishedDate")));
                news.setCrawlDate(parseInstant(obj.getString("crawlDate")));
                rows.add(news);
            } catch (RuntimeException ignored) {
                skipped++;
            }
        }
        return new Page(rows, array.size(), skipped);
    }

    static List<String> uppercaseTickers(JSONArray raw) {
        List<String> values = new ArrayList<>();
        if (raw == null) {
            return values;
        }
        for (int i = 0; i < raw.size(); i++) {
            String ticker = raw.getString(i);
            if (ticker == null || ticker.isBlank()) {
                continue;
            }
            values.add(TiingoTsCodeNormalizer.toNewsTickerToken(ticker));
        }
        return values;
    }

    static List<String> uppercaseTags(JSONArray raw) {
        List<String> values = new ArrayList<>();
        if (raw == null) {
            return values;
        }
        for (int i = 0; i < raw.size(); i++) {
            String tag = raw.getString(i);
            if (tag == null || tag.isBlank()) {
                continue;
            }
            values.add(tag.trim().toUpperCase(Locale.ROOT));
        }
        return values;
    }

    static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ignored) {
            // 无偏移或纯日期走下面分支。
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
            // 无时区的本地时间或纯日期。
        }
        try {
            if (value.contains("T")) {
                return Instant.parse(value + "Z");
            }
            return Instant.parse(value + "T00:00:00Z");
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }
}
