package world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface UsFundNavDao {

    @Select("SELECT * FROM alphafrog_us_fund_nav " +
            "WHERE ts_code = #{tsCode} AND nav_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY nav_date")
    @Results(id = "usFundNavMap", value = {
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "nav_date", property = "navDate"),
            @Result(column = "unit_nav", property = "unitNav"),
            @Result(column = "adj_nav", property = "adjNav"),
            @Result(column = "div_cash", property = "divCash"),
            @Result(column = "split_factor", property = "splitFactor"),
            @Result(column = "volume", property = "volume"),
            @Result(column = "created_at", property = "createdAt"),
            @Result(column = "updated_at", property = "updatedAt"),
            @Result(column = "written_at", property = "writtenAt"),
            @Result(column = "data_revision", property = "dataRevision")
    })
    List<UsFundNav> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                            @Param("startDate") LocalDate startDate,
                                            @Param("endDate") LocalDate endDate);

    @Select("SELECT * FROM alphafrog_us_fund_nav " +
            "WHERE ts_code = #{tsCode} AND nav_date = #{navDate}")
    @ResultMap("usFundNavMap")
    UsFundNav getByTsCodeAndNavDate(@Param("tsCode") String tsCode,
                                    @Param("navDate") LocalDate navDate);

    @Select("SELECT nav_date FROM alphafrog_us_fund_nav " +
            "WHERE ts_code = #{tsCode} AND nav_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY nav_date")
    List<LocalDate> getExistingNavDates(@Param("tsCode") String tsCode,
                                        @Param("startDate") LocalDate startDate,
                                        @Param("endDate") LocalDate endDate);

    @Select("SELECT * FROM alphafrog_us_fund_nav " +
            "WHERE ts_code = #{tsCode} ORDER BY nav_date DESC LIMIT #{limit}")
    @ResultMap("usFundNavMap")
    List<UsFundNav> getLatestByTsCode(@Param("tsCode") String tsCode,
                                      @Param("limit") int limit);

    @Insert("INSERT INTO alphafrog_us_fund_nav " +
            "(ts_code, nav_date, unit_nav, adj_nav, div_cash, split_factor, volume, created_at, updated_at, written_at, data_revision) " +
            "VALUES (#{tsCode}, #{navDate}, #{unitNav}, #{adjNav}, #{divCash}, #{splitFactor}, #{volume}, " +
            "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, timezone('Asia/Shanghai', now()), 1) " +
            "ON CONFLICT (ts_code, nav_date) DO UPDATE SET " +
            "unit_nav = EXCLUDED.unit_nav, adj_nav = EXCLUDED.adj_nav, " +
            "div_cash = EXCLUDED.div_cash, split_factor = EXCLUDED.split_factor, " +
            "volume = EXCLUDED.volume, updated_at = CURRENT_TIMESTAMP")
    int upsert(UsFundNav row);
}
