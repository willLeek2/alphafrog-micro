package world.willfrog.alphafrogmicro.market.persistence.dao.rag;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.rag.UsMarketNews;

import java.time.Instant;
import java.util.List;

@Mapper
public interface UsMarketNewsDao {

    @Select("SELECT * FROM alphafrog_us_market_news WHERE tiingo_id = #{tiingoId}")
    @Results(id = "usMarketNewsMap", value = {
            @Result(column = "id", property = "id"),
            @Result(column = "tiingo_id", property = "tiingoId"),
            @Result(column = "title", property = "title"),
            @Result(column = "url", property = "url"),
            @Result(column = "description", property = "description"),
            @Result(column = "source", property = "source"),
            @Result(column = "tickers_json", property = "tickersJson"),
            @Result(column = "tags_json", property = "tagsJson"),
            @Result(column = "published_date", property = "publishedDate"),
            @Result(column = "crawl_date", property = "crawlDate"),
            @Result(column = "created_at", property = "createdAt")
    })
    UsMarketNews getByTiingoId(@Param("tiingoId") long tiingoId);

    @Select("SELECT * FROM alphafrog_us_market_news " +
            "WHERE crawl_date >= #{startCrawlDate} " +
            "ORDER BY crawl_date DESC LIMIT #{limit}")
    @ResultMap("usMarketNewsMap")
    List<UsMarketNews> listByCrawlDateFrom(@Param("startCrawlDate") Instant startCrawlDate,
                                           @Param("limit") int limit);

    @Insert("INSERT INTO alphafrog_us_market_news " +
            "(tiingo_id, title, url, description, source, tickers_json, tags_json, " +
            " published_date, crawl_date, created_at) " +
            "VALUES (#{tiingoId}, #{title}, #{url}, #{description}, #{source}, " +
            "#{tickersJson}::jsonb, #{tagsJson}::jsonb, #{publishedDate}, #{crawlDate}, CURRENT_TIMESTAMP) " +
            "ON CONFLICT (tiingo_id) DO UPDATE SET " +
            "title = EXCLUDED.title, url = EXCLUDED.url, description = EXCLUDED.description, " +
            "source = EXCLUDED.source, tickers_json = EXCLUDED.tickers_json, " +
            "tags_json = EXCLUDED.tags_json, published_date = EXCLUDED.published_date, " +
            "crawl_date = EXCLUDED.crawl_date")
    int upsert(UsMarketNews row);
}
