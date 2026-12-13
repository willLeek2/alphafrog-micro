package world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;

import java.util.List;

/**
 * 美国场内基金净值只读查询。
 * 写入方法由需求 10 补充。
 */
@Mapper
public interface UsFundNavDao {

    @Select("SELECT * FROM alphafrog_us_fund_nav " +
            "WHERE ts_code = #{tsCode} AND nav_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY nav_date")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "nav_date", property = "navDate"),
            @Result(column = "unit_nav", property = "unitNav")
    })
    List<UsFundNav> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                            @Param("startDate") long startDate,
                                            @Param("endDate") long endDate);

    @Select("SELECT * FROM alphafrog_us_fund_nav " +
            "WHERE ts_code = #{tsCode} AND nav_date = #{navDate}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "nav_date", property = "navDate"),
            @Result(column = "unit_nav", property = "unitNav")
    })
    UsFundNav getByTsCodeAndNavDate(@Param("tsCode") String tsCode,
                                    @Param("navDate") long navDate);

    @Select("SELECT nav_date FROM alphafrog_us_fund_nav " +
            "WHERE ts_code = #{tsCode} AND nav_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY nav_date")
    List<Long> getExistingNavDates(@Param("tsCode") String tsCode,
                                   @Param("startDate") long startDate,
                                   @Param("endDate") long endDate);

    @Select("SELECT * FROM alphafrog_us_fund_nav " +
            "WHERE ts_code = #{tsCode} ORDER BY nav_date DESC LIMIT #{limit}")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "nav_date", property = "navDate"),
            @Result(column = "unit_nav", property = "unitNav")
    })
    List<UsFundNav> getLatestByTsCode(@Param("tsCode") String tsCode,
                                      @Param("limit") int limit);
}
