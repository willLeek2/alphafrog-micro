package world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.crypto;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.crypto.CryptoDaily;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface CryptoDailyDao {

    @Select("SELECT * FROM alphafrog_crypto_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date BETWEEN #{startDate} AND #{endDate} " +
            "ORDER BY trade_date")
    @Results(id = "cryptoDailyMap", value = {
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "ticker", property = "ticker"),
            @Result(column = "base_currency", property = "baseCurrency"),
            @Result(column = "quote_currency", property = "quoteCurrency"),
            @Result(column = "trade_date", property = "tradeDate"),
            @Result(column = "open", property = "open"),
            @Result(column = "high", property = "high"),
            @Result(column = "low", property = "low"),
            @Result(column = "close", property = "close"),
            @Result(column = "volume", property = "volume"),
            @Result(column = "volume_notional", property = "volumeNotional"),
            @Result(column = "trade_count", property = "tradeCount"),
            @Result(column = "created_at", property = "createdAt"),
            @Result(column = "updated_at", property = "updatedAt")
    })
    List<CryptoDaily> getByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                              @Param("startDate") LocalDate startDate,
                                              @Param("endDate") LocalDate endDate);

    @Select("SELECT * FROM alphafrog_crypto_daily " +
            "WHERE ts_code = #{tsCode} AND trade_date = #{tradeDate}")
    @ResultMap("cryptoDailyMap")
    CryptoDaily getByTsCodeAndTradeDate(@Param("tsCode") String tsCode,
                                        @Param("tradeDate") LocalDate tradeDate);

    @Select("SELECT * FROM alphafrog_crypto_daily " +
            "WHERE ts_code = #{tsCode} ORDER BY trade_date DESC LIMIT #{limit}")
    @ResultMap("cryptoDailyMap")
    List<CryptoDaily> getLatestByTsCode(@Param("tsCode") String tsCode,
                                        @Param("limit") int limit);

    @Insert("INSERT INTO alphafrog_crypto_daily " +
            "(ts_code, ticker, base_currency, quote_currency, trade_date, " +
            " open, high, low, close, volume, volume_notional, trade_count, created_at, updated_at) " +
            "VALUES (#{tsCode}, #{ticker}, #{baseCurrency}, #{quoteCurrency}, #{tradeDate}, " +
            "#{open}, #{high}, #{low}, #{close}, #{volume}, #{volumeNotional}, #{tradeCount}, " +
            "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP) " +
            "ON CONFLICT (ts_code, trade_date) DO UPDATE SET " +
            "ticker = EXCLUDED.ticker, base_currency = EXCLUDED.base_currency, " +
            "quote_currency = EXCLUDED.quote_currency, open = EXCLUDED.open, high = EXCLUDED.high, " +
            "low = EXCLUDED.low, close = EXCLUDED.close, volume = EXCLUDED.volume, " +
            "volume_notional = EXCLUDED.volume_notional, trade_count = EXCLUDED.trade_count, " +
            "updated_at = CURRENT_TIMESTAMP")
    int upsert(CryptoDaily row);
}
