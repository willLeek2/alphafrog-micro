package world.willfrog.alphafrogmicro.market.persistence.dao.rag;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.rag.UsMarketNews;

import java.util.List;

/**
 * 美股市场新闻只读查询。
 * 写入方法由需求 10 补充。
 */
@Mapper
public interface UsMarketNewsDao {

    @Select("SELECT * FROM alphafrog_us_market_news " +
            "WHERE ts_code = #{tsCode} AND published_at BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY published_at")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "title", property = "title"),
            @Result(column = "url", property = "url"),
            @Result(column = "source", property = "source"),
            @Result(column = "published_at", property = "publishedAt"),
            @Result(column = "summary", property = "summary"),
            @Result(column = "extended", property = "extended")
    })
    List<UsMarketNews> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                               @Param("startDate") long startDate,
                                               @Param("endDate") long endDate);

    @Select("SELECT * FROM alphafrog_us_market_news " +
            "WHERE ts_code = #{tsCode} ORDER BY published_at DESC LIMIT #{limit} OFFSET #{offset}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "title", property = "title"),
            @Result(column = "url", property = "url"),
            @Result(column = "source", property = "source"),
            @Result(column = "published_at", property = "publishedAt"),
            @Result(column = "summary", property = "summary"),
            @Result(column = "extended", property = "extended")
    })
    List<UsMarketNews> getByTsCode(@Param("tsCode") String tsCode,
                                   @Param("limit") int limit,
                                   @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_us_market_news WHERE url = #{url} LIMIT 1")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "title", property = "title"),
            @Result(column = "url", property = "url"),
            @Result(column = "source", property = "source"),
            @Result(column = "published_at", property = "publishedAt"),
            @Result(column = "summary", property = "summary"),
            @Result(column = "extended", property = "extended")
    })
    UsMarketNews getByUrl(@Param("url") String url);
}
