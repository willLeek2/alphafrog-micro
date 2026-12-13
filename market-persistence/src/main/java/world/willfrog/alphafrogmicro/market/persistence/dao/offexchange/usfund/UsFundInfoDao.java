package world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;

import java.util.List;

/**
 * 美国场内基金基础信息只读查询。
 * 写入方法由需求 10 补充。
 */
@Mapper
public interface UsFundInfoDao {

    @Select("SELECT * FROM alphafrog_us_fund_info WHERE UPPER(ts_code) = UPPER(#{tsCode})")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "name", property = "name"),
            @Result(column = "fund_type", property = "fundType"),
            @Result(column = "currency", property = "currency"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "is_active", property = "isActive"),
            @Result(column = "extended", property = "extended")
    })
    UsFundInfo getByTsCode(@Param("tsCode") String tsCode);

    @Select("SELECT * FROM alphafrog_us_fund_info " +
            "WHERE ts_code ILIKE CONCAT('%', #{keyword}, '%') " +
            "   OR name ILIKE CONCAT('%', #{keyword}, '%') " +
            "ORDER BY ts_code LIMIT #{limit} OFFSET #{offset}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "name", property = "name"),
            @Result(column = "fund_type", property = "fundType"),
            @Result(column = "currency", property = "currency"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "is_active", property = "isActive"),
            @Result(column = "extended", property = "extended")
    })
    List<UsFundInfo> searchByKeyword(@Param("keyword") String keyword,
                                     @Param("limit") int limit,
                                     @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_us_fund_info ORDER BY ts_code LIMIT #{limit} OFFSET #{offset}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "name", property = "name"),
            @Result(column = "fund_type", property = "fundType"),
            @Result(column = "currency", property = "currency"),
            @Result(column = "exchange", property = "exchange"),
            @Result(column = "is_active", property = "isActive"),
            @Result(column = "extended", property = "extended")
    })
    List<UsFundInfo> getAll(@Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM alphafrog_us_fund_info")
    int getCount();
}
