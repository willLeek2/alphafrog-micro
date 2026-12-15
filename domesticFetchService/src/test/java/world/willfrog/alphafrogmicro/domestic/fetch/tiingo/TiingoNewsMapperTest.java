package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.market.persistence.pojo.rag.UsMarketNews;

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
}
