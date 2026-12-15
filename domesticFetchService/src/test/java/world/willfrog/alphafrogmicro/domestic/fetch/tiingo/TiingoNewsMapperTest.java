package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.market.persistence.pojo.rag.UsMarketNews;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoNewsMapperTest {

    @Test
    void ingestUppercasesTickersAndTagsAndMapsBrkDotAToHyphen() {
        String json = """
                [{"id":11,"title":"t","url":"u","description":"d","source":"reuters.com",
                  "tickers":["aapl","brk.a"],"tags":["Earnings","macro-economy"],
                  "publishedDate":"2024-01-01T12:00:00.000Z","crawlDate":"2024-01-01T12:05:00.000Z"}]
                """;
        List<UsMarketNews> rows = TiingoNewsMapper.parse(json);
        assertEquals(1, rows.size());
        JSONArray tickers = JSON.parseArray(rows.get(0).getTickersJson());
        JSONArray tags = JSON.parseArray(rows.get(0).getTagsJson());
        assertEquals("AAPL", tickers.getString(0));
        assertEquals("BRK-A", tickers.getString(1));
        assertEquals("EARNINGS", tags.getString(0));
        assertEquals("MACRO-ECONOMY", tags.getString(1));
        assertTrue(tickers.getString(1).contains("-"));
    }

    @Test
    void parseInstantAcceptsNegativePositiveZAndDateOnly() {
        assertEquals(Instant.parse("2026-12-08T20:30:00Z"),
                TiingoNewsMapper.parseInstant("2026-12-08T15:30:00-05:00"));
        assertEquals(Instant.parse("2026-12-08T07:30:00Z"),
                TiingoNewsMapper.parseInstant("2026-12-08T15:30:00+08:00"));
        assertEquals(Instant.parse("2024-01-01T12:00:00.000Z"),
                TiingoNewsMapper.parseInstant("2024-01-01T12:00:00.000Z"));
        assertEquals(Instant.parse("2024-01-01T00:00:00Z"),
                TiingoNewsMapper.parseInstant("2024-01-01"));
    }

    @Test
    void badRowDoesNotDropTheRestOfThePage() {
        String json = """
                [{"id":1,"title":"ok","publishedDate":"2026-12-08T15:30:00-05:00","crawlDate":"2026-12-08T15:31:00-05:00"},
                 {"id":2,"title":"bad","publishedDate":"not-a-time","crawlDate":"also-bad"},
                 {"id":3,"title":"ok2","publishedDate":"2024-01-02T00:00:00Z","crawlDate":"2024-01-02T00:00:01Z"}]
                """;
        List<UsMarketNews> rows = TiingoNewsMapper.parse(json);
        assertEquals(3, rows.size());
        assertEquals(Instant.parse("2026-12-08T20:30:00Z"), rows.get(0).getPublishedDate());
        assertEquals(null, rows.get(1).getPublishedDate());
        assertEquals(Instant.parse("2024-01-02T00:00:00Z"), rows.get(2).getPublishedDate());
    }

    @Test
    void parsePageCountsRawArrayLengthWhenSkippingBadRecords() {
        String json = """
                [{"title":"missing-id"},
                 {"id":2,"title":"ok","publishedDate":"2024-01-02T00:00:00Z","crawlDate":"2024-01-02T00:00:01Z"}]
                """;
        TiingoNewsMapper.Page page = TiingoNewsMapper.parsePage(json);
        assertEquals(2, page.rawCount());
        assertEquals(1, page.skipped());
        assertEquals(1, page.rows().size());
    }
}
