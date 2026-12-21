package world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;

import java.util.List;

@Mapper
public interface UsFundInfoDao {

    @Select("SELECT * FROM alphafrog_us_fund_info WHERE UPPER(ts_code) = UPPER(#{tsCode})")
    @Results(id = "usFundInfoMap", value = {
            @Result(column = "id", property = "id"),
            @Result(column = "ts_code", property = "tsCode"),
            @Result(column = "ticker", property = "ticker"),
            @Result(column = "perma_ticker", property = "permaTicker"),
            @Result(column = "open_figi", property = "openFigi"),
            @Result(column = "name", property = "name"),
            @Result(column = "exchange_code", property = "exchangeCode"),
            @Result(column = "asset_type", property = "assetType"),
            @Result(column = "price_currency", property = "priceCurrency"),
            @Result(column = "description", property = "description"),
            @Result(column = "start_date", property = "startDate"),
            @Result(column = "end_date", property = "endDate"),
            @Result(column = "is_active", property = "isActive")
    })
    UsFundInfo getByTsCode(@Param("tsCode") String tsCode);

    @Select("SELECT * FROM alphafrog_us_fund_info WHERE UPPER(ticker) = UPPER(#{ticker})")
    @ResultMap("usFundInfoMap")
    UsFundInfo getByTicker(@Param("ticker") String ticker);

    @Select("SELECT * FROM alphafrog_us_fund_info " +
            "WHERE ticker ILIKE CONCAT('%', #{keyword}, '%') " +
            "   OR name ILIKE CONCAT('%', #{keyword}, '%') " +
            "   OR ts_code ILIKE CONCAT('%', #{keyword}, '%') " +
            "ORDER BY ts_code LIMIT #{limit} OFFSET #{offset}")
    @ResultMap("usFundInfoMap")
    List<UsFundInfo> searchByKeyword(@Param("keyword") String keyword,
                                     @Param("limit") int limit,
                                     @Param("offset") int offset);

    @Select("SELECT * FROM alphafrog_us_fund_info ORDER BY ts_code LIMIT #{limit} OFFSET #{offset}")
    @ResultMap("usFundInfoMap")
    List<UsFundInfo> getAll(@Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM alphafrog_us_fund_info")
    int getCount();

    @Select("SELECT * FROM alphafrog_us_fund_info " +
            "WHERE is_active IS TRUE AND (name IS NULL OR name = '') " +
            "ORDER BY ts_code LIMIT #{limit}")
    @ResultMap("usFundInfoMap")
    List<UsFundInfo> listActiveMissingName(@Param("limit") int limit);

    @Insert("INSERT INTO alphafrog_us_fund_info " +
            "(ts_code, ticker, perma_ticker, open_figi, name, exchange_code, asset_type, " +
            " price_currency, description, start_date, end_date, is_active) " +
            "VALUES (#{tsCode}, #{ticker}, #{permaTicker}, #{openFigi}, #{name}, #{exchangeCode}, " +
            "COALESCE(#{assetType}, 'Mutual Fund'), COALESCE(#{priceCurrency}, 'USD'), " +
            "#{description}, #{startDate}, #{endDate}, #{isActive}) " +
            "ON CONFLICT (ts_code) DO UPDATE SET " +
            "ticker = EXCLUDED.ticker, " +
            "exchange_code = EXCLUDED.exchange_code, " +
            "asset_type = EXCLUDED.asset_type, " +
            "price_currency = EXCLUDED.price_currency, " +
            "start_date = EXCLUDED.start_date, " +
            "end_date = EXCLUDED.end_date, " +
            "is_active = EXCLUDED.is_active, " +
            "name = COALESCE(EXCLUDED.name, alphafrog_us_fund_info.name), " +
            "description = COALESCE(EXCLUDED.description, alphafrog_us_fund_info.description), " +
            "perma_ticker = COALESCE(EXCLUDED.perma_ticker, alphafrog_us_fund_info.perma_ticker), " +
            "open_figi = COALESCE(EXCLUDED.open_figi, alphafrog_us_fund_info.open_figi)")
    int upsert(UsFundInfo row);
}
