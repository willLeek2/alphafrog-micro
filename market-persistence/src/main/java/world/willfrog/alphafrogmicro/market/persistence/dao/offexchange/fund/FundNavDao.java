package world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundNav;

import java.util.List;

@Mapper
public interface FundNavDao {

    @Insert("insert into alphafrog_fund_nav(ts_code, ann_date, nav_date, unit_nav, accum_nav, accum_div, net_asset, total_net_asset, adj_nav, written_at, data_revision) " +
            "values(#{tsCode}, #{annDate}, #{navDate}, #{unitNav}, #{accumNav}, #{accumDiv}, #{netAsset}, #{totalNetAsset}, #{adjNav}, timezone('Asia/Shanghai', now()), 1)" +
            "ON CONFLICT do nothing")
    int insertFundNav(FundNav fundNav);

    @Select("select * from alphafrog_fund_nav where ts_code = #{tsCode} " +
            "and nav_date >= #{startDateTimestamp} and nav_date <= #{endDateTimestamp}")
    List<FundNav> getFundNavsByTsCodeAndDateRange(@Param("tsCode") String tsCode,
                                                  @Param("startDateTimestamp") long startDateTimestamp,
                                                  @Param("endDateTimestamp") long endDateTimestamp);

}