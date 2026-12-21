package world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund;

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

    @Select({
            "WITH locked AS (",
            "  SELECT * FROM alphafrog_us_fund_nav",
            "  WHERE ts_code = #{tsCode} AND nav_date = #{navDate} FOR UPDATE",
            "), inserted AS (",
            "  INSERT INTO alphafrog_us_fund_nav",
            "  (ts_code, nav_date, unit_nav, adj_nav, div_cash, split_factor, volume,",
            "   created_at, updated_at, written_at, data_revision)",
            "  SELECT #{tsCode}, #{navDate}, #{unitNav}::numeric(20,6), #{adjNav}::numeric(20,6),",
            "         #{divCash}::numeric(20,6), #{splitFactor}::numeric(20,6), #{volume}::bigint,",
            "         CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, timezone('Asia/Shanghai', now()), 1",
            "  WHERE NOT EXISTS (SELECT 1 FROM locked)",
            "  RETURNING id",
            "), archived AS (",
            "  INSERT INTO alphafrog_us_fund_nav_history",
            "  (ts_code, nav_date, unit_nav, adj_nav, div_cash, split_factor, volume,",
            "   written_at, created_at, updated_at, data_revision, archived_at)",
            "  SELECT ts_code, nav_date, unit_nav, adj_nav, div_cash, split_factor, volume,",
            "         written_at, created_at, updated_at, COALESCE(data_revision, 0), timezone('Asia/Shanghai', now())",
            "  FROM locked",
            "  WHERE unit_nav IS DISTINCT FROM #{unitNav}::numeric(20,6)",
            "     OR adj_nav IS DISTINCT FROM #{adjNav}::numeric(20,6)",
            "     OR div_cash IS DISTINCT FROM #{divCash}::numeric(20,6)",
            "     OR split_factor IS DISTINCT FROM #{splitFactor}::numeric(20,6)",
            "     OR volume IS DISTINCT FROM #{volume}::bigint",
            "  RETURNING id",
            "), updated AS (",
            "  UPDATE alphafrog_us_fund_nav AS live SET",
            "    unit_nav = #{unitNav}::numeric(20,6), adj_nav = #{adjNav}::numeric(20,6),",
            "    div_cash = #{divCash}::numeric(20,6), split_factor = #{splitFactor}::numeric(20,6),",
            "    volume = #{volume}::bigint,",
            "    updated_at = CURRENT_TIMESTAMP, written_at = timezone('Asia/Shanghai', now()),",
            "    data_revision = COALESCE(live.data_revision, 0) + 1",
            "  FROM locked",
            "  WHERE live.ts_code = locked.ts_code AND live.nav_date = locked.nav_date",
            "    AND (locked.unit_nav IS DISTINCT FROM #{unitNav}::numeric(20,6)",
            "     OR locked.adj_nav IS DISTINCT FROM #{adjNav}::numeric(20,6)",
            "     OR locked.div_cash IS DISTINCT FROM #{divCash}::numeric(20,6)",
            "     OR locked.split_factor IS DISTINCT FROM #{splitFactor}::numeric(20,6)",
            "     OR locked.volume IS DISTINCT FROM #{volume}::bigint)",
            "  RETURNING live.id",
            ")",
            "SELECT COALESCE((SELECT COUNT(*) FROM inserted), 0) + COALESCE((SELECT COUNT(*) FROM updated), 0)"
    })
    int upsert(UsFundNav row);
}
