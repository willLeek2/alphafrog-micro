package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface UsStockDailyDao {

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    @Results(id = "usStockDailyMap", value = {
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "trade_date", property = "tradeDate"),
            @Result(column = "open", property = "open"),
            @Result(column = "high", property = "high"),
            @Result(column = "low", property = "low"),
            @Result(column = "close", property = "close"),
            @Result(column = "volume", property = "volume"),
            @Result(column = "adj_open", property = "adjOpen"),
            @Result(column = "adj_high", property = "adjHigh"),
            @Result(column = "adj_low", property = "adjLow"),
            @Result(column = "adj_close", property = "adjClose"),
            @Result(column = "adj_volume", property = "adjVolume"),
            @Result(column = "div_cash", property = "divCash"),
            @Result(column = "split_factor", property = "splitFactor"),
            @Result(column = "created_at", property = "createdAt"),
            @Result(column = "updated_at", property = "updatedAt"),
            @Result(column = "written_at", property = "writtenAt"),
            @Result(column = "data_revision", property = "dataRevision")
    })
    List<UsStockDaily> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                               @Param("startDate") LocalDate startDate,
                                               @Param("endDate") LocalDate endDate);

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}")
    @ResultMap("usStockDailyMap")
    UsStockDaily getByTsCodeAndTradeDate(@Param("tsCode") String tsCode,
                                         @Param("tradeDate") LocalDate tradeDate);

    @Select("SELECT trade_date FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    List<LocalDate> getExistingTradeDates(@Param("tsCode") String tsCode,
                                          @Param("startDate") LocalDate startDate,
                                          @Param("endDate") LocalDate endDate);

    @Select("SELECT * FROM alphafrog_us_stock_daily " +
            "WHERE ts_code = #{tsCode} ORDER BY trade_date DESC LIMIT #{limit}")
    @ResultMap("usStockDailyMap")
    List<UsStockDaily> getLatestByTsCode(@Param("tsCode") String tsCode,
                                         @Param("limit") int limit);

    @Select({
            "WITH locked AS (",
            "  SELECT * FROM alphafrog_us_stock_daily",
            "  WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate} FOR UPDATE",
            "), inserted AS (",
            "  INSERT INTO alphafrog_us_stock_daily",
            "  (ts_code, trade_date, open, high, low, close, volume,",
            "   adj_open, adj_high, adj_low, adj_close, adj_volume, div_cash, split_factor,",
            "   created_at, updated_at, written_at, data_revision)",
            "  SELECT #{tsCode}, #{tradeDate}, #{open}::numeric(20,6), #{high}::numeric(20,6),",
            "         #{low}::numeric(20,6), #{close}::numeric(20,6), #{volume}::bigint,",
            "         #{adjOpen}::numeric(20,6), #{adjHigh}::numeric(20,6), #{adjLow}::numeric(20,6),",
            "         #{adjClose}::numeric(20,6), #{adjVolume}::bigint, #{divCash}::numeric(20,6),",
            "         #{splitFactor}::numeric(20,6),",
            "         CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, timezone('Asia/Shanghai', now()), 1",
            "  WHERE NOT EXISTS (SELECT 1 FROM locked)",
            "  RETURNING id",
            "), archived AS (",
            "  INSERT INTO alphafrog_us_stock_daily_history",
            "  (ts_code, trade_date, open, high, low, close, volume,",
            "   adj_open, adj_high, adj_low, adj_close, adj_volume, div_cash, split_factor,",
            "   written_at, created_at, updated_at, data_revision, archived_at)",
            "  SELECT ts_code, trade_date, open, high, low, close, volume,",
            "         adj_open, adj_high, adj_low, adj_close, adj_volume, div_cash, split_factor,",
            "         written_at, created_at, updated_at, COALESCE(data_revision, 0), timezone('Asia/Shanghai', now())",
            "  FROM locked",
            "  WHERE open IS DISTINCT FROM #{open}::numeric(20,6) OR high IS DISTINCT FROM #{high}::numeric(20,6)",
            "     OR low IS DISTINCT FROM #{low}::numeric(20,6) OR close IS DISTINCT FROM #{close}::numeric(20,6)",
            "     OR volume IS DISTINCT FROM #{volume}::bigint OR adj_open IS DISTINCT FROM #{adjOpen}::numeric(20,6)",
            "     OR adj_high IS DISTINCT FROM #{adjHigh}::numeric(20,6) OR adj_low IS DISTINCT FROM #{adjLow}::numeric(20,6)",
            "     OR adj_close IS DISTINCT FROM #{adjClose}::numeric(20,6) OR adj_volume IS DISTINCT FROM #{adjVolume}::bigint",
            "     OR div_cash IS DISTINCT FROM #{divCash}::numeric(20,6) OR split_factor IS DISTINCT FROM #{splitFactor}::numeric(20,6)",
            "  RETURNING id",
            "), updated AS (",
            "  UPDATE alphafrog_us_stock_daily AS live SET",
            "    open = #{open}::numeric(20,6), high = #{high}::numeric(20,6), low = #{low}::numeric(20,6),",
            "    close = #{close}::numeric(20,6), volume = #{volume}::bigint,",
            "    adj_open = #{adjOpen}::numeric(20,6), adj_high = #{adjHigh}::numeric(20,6),",
            "    adj_low = #{adjLow}::numeric(20,6), adj_close = #{adjClose}::numeric(20,6),",
            "    adj_volume = #{adjVolume}::bigint, div_cash = #{divCash}::numeric(20,6),",
            "    split_factor = #{splitFactor}::numeric(20,6),",
            "    updated_at = CURRENT_TIMESTAMP, written_at = timezone('Asia/Shanghai', now()),",
            "    data_revision = COALESCE(live.data_revision, 0) + 1",
            "  FROM locked",
            "  WHERE live.ts_code = locked.ts_code AND live.trade_date = locked.trade_date",
            "    AND (locked.open IS DISTINCT FROM #{open}::numeric(20,6) OR locked.high IS DISTINCT FROM #{high}::numeric(20,6)",
            "     OR locked.low IS DISTINCT FROM #{low}::numeric(20,6) OR locked.close IS DISTINCT FROM #{close}::numeric(20,6)",
            "     OR locked.volume IS DISTINCT FROM #{volume}::bigint OR locked.adj_open IS DISTINCT FROM #{adjOpen}::numeric(20,6)",
            "     OR locked.adj_high IS DISTINCT FROM #{adjHigh}::numeric(20,6) OR locked.adj_low IS DISTINCT FROM #{adjLow}::numeric(20,6)",
            "     OR locked.adj_close IS DISTINCT FROM #{adjClose}::numeric(20,6) OR locked.adj_volume IS DISTINCT FROM #{adjVolume}::bigint",
            "     OR locked.div_cash IS DISTINCT FROM #{divCash}::numeric(20,6) OR locked.split_factor IS DISTINCT FROM #{splitFactor}::numeric(20,6))",
            "  RETURNING live.id",
            ")",
            "SELECT COALESCE((SELECT COUNT(*) FROM inserted), 0) + COALESCE((SELECT COUNT(*) FROM updated), 0)"
    })
    int upsert(UsStockDaily row);
}
