package world.willfrog.alphafrogmicro.asset.offexchange.query;

import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundPortfolio;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;

import java.util.List;

/**
 * 场外资产（公募基金 / 美国共同基金）查询领域服务。
 *
 * 这个接口只出现数据库实体，不出现任何 proto 类型；新契约
 * {@code OffExchangeAssetService} 与旧契约 {@code DomesticFundService} 的兼容实现
 * 都调用这里，保证业务逻辑只有一份。
 */
public interface FundQueryService {

    /**
     * 按基金代码查询基金基础信息。
     * 旧语义：精确匹配（大小写不敏感），limit 100、offset 0，最多返回 100 条。
     */
    List<FundInfo> findFundInfoByTsCode(String tsCode);

    /**
     * 按关键词检索境内公募基金。
     * 先查 MeiliSearch（limit 100）；引擎调用异常时才回退数据库，
     * 回退时同时做代码片段模糊查询与名称模糊查询并去重。
     */
    List<FundInfo> searchFunds(String keyword, int limit);

    /** 按基金代码与净值日期范围查询境内基金净值。 */
    List<FundNav> getFundNavs(String tsCode, long startDate, long endDate);

    /** 按基金代码与持仓截止日期范围查询境内基金持仓。 */
    List<FundPortfolio> getFundPortfolio(String tsCode, long startDate, long endDate);

    /** 按持仓股票代码与持仓截止日期范围查询境内基金持仓。 */
    List<FundPortfolio> getFundPortfolioBySymbol(String symbol, long startDate, long endDate);

    /** 按基金代码与交易日期范围查询 ETF 份额规模（旧基金服务复用这张表）。 */
    List<EtfShareSize> getEtfShareSizes(String tsCode, long startDate, long endDate);

    /**
     * 按代码查询美国共同基金基础信息。
     * Tiingo 两张新表本轮可能尚未建表：缺表时返回空列表并记 warn，不抛异常。
     */
    List<UsFundInfo> findUsFundInfoByTsCode(String tsCode);

    /**
     * 按关键词检索美国共同基金。
     * 关键词为 {@code %} 或空串时跳过 MeiliSearch，直接按 SQL LIMIT 列出；
     * 其它关键词先查 {@code us_funds}，引擎异常时再按 ts_code 精确回数据库。
     * 缺表时返回空列表并记 warn，不抛异常。
     */
    List<UsFundInfo> searchUsFunds(String keyword, int limit);

    /**
     * 按代码与净值日期范围查询美国共同基金净值。
     * {@code startDate}/{@code endDate} 是毫秒时间戳，按 America/New_York 当日零点换成 {@code LocalDate} 再查库。
     * 缺表时返回空列表并记 warn，不抛异常。
     */
    List<UsFundNav> getUsFundNavs(String tsCode, long startDate, long endDate);
}
