package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock;

import org.apache.ibatis.annotations.*;
import org.springframework.cache.annotation.Cacheable;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;

import java.util.List;
import java.util.Map;

@Mapper
public interface StockInfoDao {

    @Insert("INSERT INTO alphafrog_stock_info (ts_code, symbol, name, area, industry, fullname, enname, cnspell, market," +
            " exchange, curr_type, list_status, list_date, delist_date, is_hs, act_name, act_ent_type) " +
            "VALUES (#{tsCode}, #{symbol}, #{name}, #{area}, #{industry}, #{fullName}, #{enName}, #{cnspell}, #{market}," +
            " #{exchange}, #{currType}, #{listStatus}, #{listDate}, #{delistDate}, #{isHs}, #{actName}, #{actEntType})" +
            "ON CONFLICT (ts_code, symbol) DO NOTHING")
    Integer insertStockInfo(StockInfo stockInfo);

    @Select("SELECT * FROM alphafrog_stock_info WHERE UPPER(ts_code) = UPPER(#{tsCode}) LIMIT #{limit} OFFSET #{offset}")
    @Results({
            @Result(column = "id", property = "stockInfoId"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "symbol", property = "symbol"),
            @Result(column = "name", property = "name"),
            @Result(column = "area", property = "area"),
            @Result(column = "industry", property = "industry"),
            @Result(column = "fullname", property = "fullName"),
            @Result(column = "enname", property = "enName"),
            @Result(column = "cnspell", property = "cnspell"),
            @Result(column = "market", property = "market"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "curr_type", property = "currType"),
            @Result(column = "list_status", property = "listStatus"),
            @Result(column = "list_date", property = "listDate"),
            @Result(column = "delist_date", property = "delistDate"),
            @Result(column = "is_hs", property = "isHs"),
            @Result(column = "act_name", property = "actName"),
            @Result(column = "act_ent_type", property = "actEntType")
    })
    @Cacheable(value = "stockInfoCacheV2", key = "'stock:info:' + #tsCode + ':' + #limit + ':' + #offset", cacheManager = "stockInfoCacheManager")
    List<StockInfo> getStockInfoByTsCode(@Param("tsCode") String tsCode, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_stock_info WHERE ts_code like CONCAT('%', #{tsCode}, '%') LIMIT #{limit} OFFSET #{offset}")
    @Results({
            @Result(column = "id", property = "stockInfoId"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "symbol", property = "symbol"),
            @Result(column = "name", property = "name"),
            @Result(column = "area", property = "area"),
            @Result(column = "industry", property = "industry"),
            @Result(column = "fullname", property = "fullName"),
            @Result(column = "enname", property = "enName"),
            @Result(column = "cnspell", property = "cnspell"),
            @Result(column = "market", property = "market"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "curr_type", property = "currType"),
            @Result(column = "list_status", property = "listStatus"),
            @Result(column = "list_date", property = "listDate"),
            @Result(column = "delist_date", property = "delistDate"),
            @Result(column = "is_hs", property = "isHs"),
            @Result(column = "act_name", property = "actName"),
            @Result(column = "act_ent_type", property = "actEntType")
    })
    @Cacheable(value = "stockInfoCacheV2", key = "'stock:info:like:' + #tsCode + ':' + #limit + ':' + #offset", cacheManager = "stockInfoCacheManager")
    List<StockInfo> searchStockInfoByTsCodeLike(@Param("tsCode") String tsCode, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_stock_info WHERE fullname like CONCAT('%', #{fullName}, '%') LIMIT #{limit} OFFSET #{offset}")
    List<StockInfo> getStockInfoByFullName(@Param("fullName") String fullName, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_stock_info WHERE name like CONCAT('%', #{name}, '%') LIMIT #{limit} OFFSET #{offset}")
    List<StockInfo> getStockInfoByName(@Param("name") String name, @Param("limit") int limit, @Param("offset") int offset);


    @Select("SELECT ts_code FROM alphafrog_stock_info OFFSET #{offset} LIMIT #{limit}")
    List<String> getStockTsCode(@Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM alphafrog_stock_info")
    int getStockInfoCount();

    @Select("SELECT * FROM alphafrog_stock_info ORDER BY ts_code LIMIT #{limit} OFFSET #{offset}")
    @Results({
            @Result(column = "id", property = "stockInfoId"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "symbol", property = "symbol"),
            @Result(column = "name", property = "name"),
            @Result(column = "area", property = "area"),
            @Result(column = "industry", property = "industry"),
            @Result(column = "fullname", property = "fullName"),
            @Result(column = "enname", property = "enName"),
            @Result(column = "cnspell", property = "cnspell"),
            @Result(column = "market", property = "market"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "curr_type", property = "currType"),
            @Result(column = "list_status", property = "listStatus"),
            @Result(column = "list_date", property = "listDate"),
            @Result(column = "delist_date", property = "delistDate"),
            @Result(column = "is_hs", property = "isHs"),
            @Result(column = "act_name", property = "actName"),
            @Result(column = "act_ent_type", property = "actEntType")
    })
    List<StockInfo> getAllStockInfo(@Param("offset") int offset, @Param("limit") int limit);

    @Select("WITH candidates AS (" +
            "  SELECT stock.ts_code, BTRIM(stock.name) AS name " +
            "  FROM alphafrog_stock_info stock " +
            "  WHERE stock.list_status = 'L' " +
            "    AND stock.ts_code IS NOT NULL " +
            "    AND NULLIF(BTRIM(stock.name), '') IS NOT NULL " +
            "  ORDER BY random() " +
            "  LIMIT #{candidateLimit}" +
            ") " +
            "SELECT c.ts_code AS ts_code, c.name AS name, " +
            "       COUNT(*) AS daily_count, AVG(d.amount) AS average_amount " +
            "FROM candidates c " +
            "JOIN alphafrog_stock_daily d ON d.ts_code = c.ts_code " +
            "WHERE d.trade_date BETWEEN #{startDate} AND #{endDate} " +
            "GROUP BY c.ts_code, c.name " +
            "HAVING COUNT(*) >= #{requiredDailyCount} " +
            "   AND (CAST(#{minAverageAmount} AS DOUBLE PRECISION) IS NULL " +
            "        OR AVG(d.amount) >= CAST(#{minAverageAmount} AS DOUBLE PRECISION)) " +
            "ORDER BY random()")
    List<Map<String, Object>> getEligibleRandomStocks(
            @Param("startDate") Long startDate,
            @Param("endDate") Long endDate,
            @Param("requiredDailyCount") int requiredDailyCount,
            @Param("minAverageAmount") Double minAverageAmount,
            @Param("candidateLimit") int candidateLimit);

    @Select("SELECT MIN(delist_date) FROM alphafrog_stock_info "
            + "WHERE UPPER(ts_code) = UPPER(#{tsCode}) "
            + "AND delist_date IS NOT NULL AND delist_date > 0")
    Long getEarliestPositiveDelistDate(@Param("tsCode") String tsCode);

}
