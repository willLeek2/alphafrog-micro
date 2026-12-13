package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;

import java.util.List;

/**
 * 美股基础信息只读查询。
 * 写入方法由需求 10 补充。
 */
@Mapper
public interface UsStockInfoDao {

    @Select("SELECT * FROM alphafrog_us_stock_info WHERE UPPER(ts_code) = UPPER(#{tsCode})")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "ticker", property = "ticker"),
            @Result(column = "name", property = "name"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "asset_type", property = "assetType"),
            @Result(column = "currency", property = "currency"),
            @Result(column = "is_active", property = "isActive"),
            @Result(column = "extended", property = "extended")
    })
    UsStockInfo getByTsCode(@Param("tsCode") String tsCode);

    @Select("SELECT * FROM alphafrog_us_stock_info " +
            "WHERE ticker ILIKE CONCAT('%', #{keyword}, '%') " +
            "   OR name ILIKE CONCAT('%', #{keyword}, '%') " +
            "ORDER BY ts_code LIMIT #{limit} OFFSET #{offset}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "ticker", property = "ticker"),
            @Result(column = "name", property = "name"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "asset_type", property = "assetType"),
            @Result(column = "currency", property = "currency"),
            @Result(column = "is_active", property = "isActive"),
            @Result(column = "extended", property = "extended")
    })
    List<UsStockInfo> searchByKeyword(@Param("keyword") String keyword,
                                      @Param("limit") int limit,
                                      @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_us_stock_info ORDER BY ts_code LIMIT #{limit} OFFSET #{offset}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "ticker", property = "ticker"),
            @Result(column = "name", property = "name"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "asset_type", property = "assetType"),
            @Result(column = "currency", property = "currency"),
            @Result(column = "is_active", property = "isActive"),
            @Result(column = "extended", property = "extended")
    })
    List<UsStockInfo> getAll(@Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM alphafrog_us_stock_info")
    int getCount();
}
